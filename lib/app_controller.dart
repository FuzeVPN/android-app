import 'dart:async';
import 'dart:convert';
import 'dart:math';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:flutter/foundation.dart'
    show ValueListenable, listEquals, mapEquals;
import 'package:flutter/material.dart';

import 'billing_controller.dart';
import 'core/amneziawg.dart';
import 'core/api_exception.dart';
import 'core/connection_timing.dart';
import 'core/connection_work.dart';
import 'core/device_inventory.dart';
import 'core/diagnostic_schema.dart' show DiagnosticMetadata;
import 'core/diagnostic_workflow.dart';
import 'core/diagnostics.dart';
import 'core/dns_filter.dart';
import 'core/excluded_apps.dart';
import 'core/google_auth.dart';
import 'core/google_credentials.dart';
import 'core/guest_accounts.dart';
import 'core/guest_operations.dart';
import 'core/ip_activation_attempt.dart';
import 'core/list_refresh.dart';
import 'core/models.dart';
import 'core/play_billing.dart';
import 'core/repositories.dart';
import 'core/review_prompt.dart';
import 'core/smart_dns.dart';
import 'core/stealth.dart';
import 'core/storage_retry.dart';
import 'core/tunnel_monitor.dart';
import 'device_selections.dart';
import 'google_auth_controller.dart';
import 'l10n/app_languages.dart';
import 'native_vpn_bridge.dart';
import 'session_renewals.dart';

part 'app_controller_account_restoration.dart';
part 'app_controller_account_settings.dart';
part 'app_controller_activation.dart';
part 'app_controller_ad_blocker.dart';
part 'app_controller_amneziawg.dart';
part 'app_controller_capacity.dart';
part 'app_controller_connection.dart';
part 'app_controller_diagnostics.dart';
part 'app_controller_favorites.dart';
part 'app_controller_google.dart';
part 'app_controller_guest.dart';
part 'app_controller_location_change.dart';
part 'app_controller_migration.dart';
part 'app_controller_offline.dart';
part 'app_controller_preferences.dart';
part 'app_controller_preparation.dart';
part 'app_controller_review.dart';
part 'app_controller_session_end.dart';
part 'app_controller_session_renewal.dart';
part 'app_controller_smart_dns.dart';
part 'app_controller_split_tunnel.dart';
part 'app_controller_stealth.dart';

/// How a notice reads: the result of what the user asked, something under
/// way or changed without harm, or a failure.
enum AppNoticeKind { success, information, error }

enum _NativeNoticeOrigin { error, recovery, restore }

class AppNotice {
  const AppNotice({
    required this.titleKey,
    required this.messageKey,
    this.kind = AppNoticeKind.error,
    this.arguments = const <String, Object?>{},
    this.diagnosticCode,
    this.requestId,
  });

  /// Said by whoever creates the notice: a failure unless told otherwise.
  final AppNoticeKind kind;

  /// Server support reference retained only while this notice is displayed.
  /// Never include it in diagnostics or persisted state.
  final String? requestId;
  final String titleKey;
  final String messageKey;
  final Map<String, Object?> arguments;

  /// Safe, non-secret reference identifying the exact failing branch.
  final String? diagnosticCode;

  /// What the user reads or copies for support: [diagnosticCode], then the
  /// server's own reference when it gave one.
  String? get supportReference => diagnosticCode == null || requestId == null
      ? diagnosticCode
      : '$diagnosticCode · $requestId';
}

class VpnAppController extends ChangeNotifier {
  VpnAppController({
    required this._api,
    required this._sessionStore,
    required this._preferences,
    required this._tunnel,
    Future<void> Function(Duration)? migrationDelay,
    this._migrationClock = DateTime.now,
    this._storageClock,
    Future<void> Function(Duration)? stealthDelay,
    this._migrationMaxPollAttempts = 45,
    this._diagnostics,
    PlayBillingGateway? billingGateway,
    BillingApiRepository? billingApi,
    GoogleCredentialGateway? googleGateway,
    GooglePendingAuthStore? googlePendingStore,
    GoogleAuthController? googleAuthOverride,
    this._apiAnswered,
  }) : _migrationDelay = migrationDelay ?? Future<void>.delayed,
       _stealthDelay = stealthDelay ?? Future<void>.delayed {
    if (_migrationMaxPollAttempts < 1) {
      throw ArgumentError.value(
        _migrationMaxPollAttempts,
        'migrationMaxPollAttempts',
        'must_be_positive',
      );
    }
    final BillingApiRepository billingRequests =
        billingApi ??
        (_api is BillingApiRepository
            ? _api as BillingApiRepository
            : const UnavailableBillingApi());
    _billing = BillingController(
      autoRestore: billingGateway is BillingSessionGateway,
      gateway: billingGateway ?? const UnavailablePlayBillingGateway(),
      api:
          _sessionStore is SessionRenewalStore ||
              _sessionStore is GuestSessionRenewalStore
          ? _RenewingBillingApi(billingRequests, _billingRequest)
          : billingRequests,
      currentAccount: () => !isSignedIn || token == null
          ? null
          : BillingAccount(
              userId: profile!.userId,
              accessToken: token!,
              scope: _sessionOperation,
              // A guest action reads its own receipts. A Google conversion
              // reads none: the access of the guest renewed under it is read
              // here, as for any new session.
              allowAutoRestore: _guestActions.allowAutoRestore,
              addressUnconfirmed: _unconfirmedAddress(profile!),
            ),
      networkMessage: _accountNetworkMessage,
    );
    _googleAuth =
        googleAuthOverride ??
        GoogleAuthController(
          api: _api is GoogleAuthApiRepository
              ? _api as GoogleAuthApiRepository
              : null,
          gateway: googleGateway,
          pendingStore: googlePendingStore,
          identity: _googleIdentity,
          identityMatches: _googleIdentityMatches,
          canBegin: _canBeginGoogle,
          admitSession: _admitGoogleSession,
          admitClaim: _admitGoogleClaim,
          renewGuest: _renewGoogleGuest,
          networkMessage: _accountNetworkMessage,
          resend: _resendPassingRefusal,
        );
    _googleAuth.addListener(_googleChanged);
    _tunnelSubscription = _tunnel.states.listen(_onTunnelState);
    _apiAnswered?.addListener(_onApiAnswered);
    _billing.addListener(_guestBillingChanged);
    _billing.addListener(_smartDnsBillingChanged);
    _diagnostics?.addListener(_notifyDiagnosticListeners);
    if (_sessionStore is SessionRenewalStore) {
      _diagnostics?.sessionRefresher = _freshAccessForDiagnostics;
    }
    if (_diagnostics != null) {
      ConnectionTiming.observerFactories.add(_timingObserver);
    }
  }

  final VpnApiRepository _api;
  late final BillingController _billing;
  BillingController get billing => _billing;
  late final GoogleAuthController _googleAuth;
  GoogleAuthController get googleAuth => _googleAuth;
  final SecureSessionStore _sessionStore;
  final AppPreferenceStore _preferences;
  final VpnTunnelGateway _tunnel;
  final Future<void> Function(Duration) _migrationDelay;
  final DateTime Function() _migrationClock;
  final Duration Function()? _storageClock;
  Duration _monotonicNow() => _storageClock?.call() ?? StorageRetry.monotonic();

  /// Bounds what a connection waits for the stealth mode (tests replace it).
  final Future<void> Function(Duration) _stealthDelay;
  final int _migrationMaxPollAttempts;
  final DiagnosticService? _diagnostics;

  /// Whether something has answered the API client since the app started.
  final ValueListenable<bool>? _apiAnswered;
  late final _diagnosticWork = DiagnosticWorkflow(
    _diagnostics,
    storeConsent: _storeDiagnosticConsent,
    syncSession: _syncDiagnosticSession,
    notify: notifyListeners,
  );
  bool get diagnosticsPreferenceFailed =>
      _diagnosticWork.unsavedConsent != null;
  bool get diagnosticsWithdrawalFailed =>
      _diagnosticWork.unsavedConsent == false;
  bool get diagnosticsPreparationFailed => _diagnosticWork.preparationFailed;
  bool get diagnosticExportFailed => _diagnosticWork.exportFailed;

  Future<void> _uiPreferenceWrites = Future<void>.value();
  final Map<String, int> _uiPreferenceEpochs = {};
  // Choices applied here whose last write failed.
  final Set<String> _unsavedUiPreferences = {};
  // Choices storage refused to read for now: unlike a choice never made, each
  // is read again until it is known or made anew ([_rereadUiPreferences]).
  final Set<String> _unreadUiPreferences = {};
  AppNotice? _unreadChoicesNotice;
  late final FavoriteSelection _favorites = FavoriteSelection(
    _preferences is FavoriteLocationStore
        ? _preferences as FavoriteLocationStore
        : null,
    isDisposed: () => _disposed,
    notify: notifyListeners,
    stored: _stored<void>,
  );
  bool get favoritesSaveFailed => _favorites.saveFailed;
  bool get favoritesLoadFailed => _favorites.loadFailed;

  late final ExcludedAppSelection _exclusions = ExcludedAppSelection(
    _splitTunnelGateway,
    isDisposed: () => _disposed,
    notify: notifyListeners,
    stored: _stored<void>,
  );
  bool get excludedAppsSaveFailed => _exclusions.saveFailed;
  bool get excludedAppsLoadFailed => _exclusions.loadFailed;

  // Ad blocker (app_controller_ad_blocker.dart), for one account session.
  _AdBlockerState? _adBlockerState;
  // Android's Private DNS names a provider for this app's VPN.
  bool _privateDnsOnVpn = false;

  /// The account screen offers the ad blocker (app_controller_ad_blocker.dart).
  bool get supportsAdBlocker => _adBlockerSupported;
  // SmartDNS (app_controller_smart_dns.dart), for one account session.
  _SmartDnsState? _smartDnsState;

  /// The account screen offers SmartDNS (app_controller_smart_dns.dart).
  bool get supportsSmartDns => _smartDnsSupported;
  // Stealth mode (app_controller_stealth.dart), for one account session, and
  // the engine linked in this build, read once.
  _StealthState? _stealthState;
  _ProfilePreparation? _profilePreparation;
  ({Timer timer, bool mandatory})? _preparationRetry;
  // The inventory follows an account across access renewals. A session end
  // detaches its pending work from the next account.
  DeviceInventory _inventory = DeviceInventory();

  /// The last read of [deviceList] failed: it shows what was known before.
  bool get deviceListMayBeOutdated => _inventory.lastReadFailed;
  set deviceListMayBeOutdated(bool value) => _inventory.lastReadFailed = value;

  /// The places where the user removed the AmneziaWG profile of this device,
  /// each with the lineage of the session.
  final _removedAmneziaAt = <(Object, String)>{};

  // A revocation of the AmneziaWG key of this device that the API may have
  // applied, while that key is still here. It outlives the session.
  ({String account, String device})? _amneziaRevocation;
  StealthEngineStatus? _stealthEngineStatus;
  bool? _amneziaEngine;
  // An API notice told again once native code described the networks: the
  // notice it replaces, which a later step may still be waiting to clear.
  final Expando<AppNotice> _refinedNotices = Expando<AppNotice>(
    'refinedNotice',
  );
  late final StreamSubscription<VpnRuntimeState> _tunnelSubscription;
  late final _monitor = TunnelMonitor(_monotonicNow, _refreshTunnelMetrics);
  late final _reviews = _createReviewPrompt();
  // Android's VPN settings could not open during this controller's life
  // (vpnSettingsUnavailable).
  bool _vpnSettingsUnavailable = false;
  // Each tunnel sample, counters included. The metrics card listens to it, so
  // a sample that only moves counters (the 1 s poll while connected) no longer
  // rebuilds the whole app.
  final ValueNotifier<VpnRuntimeState?> _tunnelSamples = ValueNotifier(null);
  SessionOperation _sessionOperation = SessionOperation();
  Future<void> _sessionWrites = Future<void>.value();
  var _ending = _SessionEnding();
  final _restoration = _AccountLoad();
  bool? _pendingVerificationNeeded;
  bool _disposed = false;
  final _guestActions = GuestActions();
  final _guestSessions = GuestSessions();
  final _guestMessages = _GuestMessages();
  late final _guestRecovery = _GuestRecoveryWork(notifyListeners);
  var _guestAccount = GuestAccount();

  Object? get _guestActionOwner => _guestActions.owner;
  _GuestRenewal? get _guestRenewal => _guestRecovery.renewal;
  bool get _guestResuming => _guestRecovery.resuming;
  bool get _guestRenewing =>
      _guestAccount.ahead.storing || (_guestRenewal?.renewing ?? false);

  /// End of the delay on actions or on the recovery of the current session.
  DateTime? get guestRetryAfter => _guestRecovery.retryAfter(_session);

  bool get _guestRecoveryDeferredHere => _guestRecovery.deferredFor(_session);

  // A registered admission (this process's, or one stored unscoped), even
  // expired or never restored, is an explicit intent to leave the guest.
  AuthSession? _registeredSession;
  // The session whose claim the server accepted, until its personal profile is
  // read. No credential is kept with it.
  Object? _claimedIdentity;
  bool get isGuestActionBusy =>
      _guestActionOwner != null ||
      _guestRecovery.retry.actionsHeld ||
      _guestRenewing ||
      _guestResuming;
  String? get guestMessageKey => _guestMessages.message;

  /// This device is registered no more, and this session cannot register it
  /// again: only an account can.
  bool get deviceNeedsAccount =>
      isSignedIn &&
      _limitedSession &&
      currentDevice == null &&
      _inventory.needsAccount(_deviceEpoch);

  /// The notice shown asks for an account, which may be created or opened at
  /// once: not behind a tunnel that carries nothing any more.
  bool get noticeNeedsAccount =>
      _limitedSession &&
      !isTunnelActive &&
      _accountNotices.contains(notice?.messageKey);
  Future<bool> beginGuestPurchase(PlaySubscriptionPlan plan) =>
      _runGuestPurchase(plan: plan);
  Future<bool> restoreGuestPurchases() => _runGuestPurchase();

  /// [onCredentialsAccepted]: as for [signIn], once the account holds these
  /// credentials, before the profile that removes the form is published.
  Future<bool> claimGuestAccount({
    required String email,
    required String password,
    VoidCallback? onCredentialsAccepted,
  }) => _claimGuestAccount(
    email: email,
    password: password,
    onCredentialsAccepted: onCredentialsAccepted,
  );
  Future<bool> refreshGuestAccount() => _refreshGuestAccount();
  // The server owns the expiry of a session it delivered in this process; the
  // device clock is trusted only for a session read back from storage.
  AuthSession? _issuedSession;
  // A delivered session the device clock already placed in the past: it is
  // never renewed on that clock again, only after a 401 (C4-04).
  AuthSession? _clockAheadSession;
  // Dismissing a notice does not reset its origin. Only the end of that
  // recovery (or restore) allows the same issue to be announced again.
  ({String code, _NativeNoticeOrigin origin})? _shownNativeError;
  // The latest native progress can precede the reply to our own end.
  SessionTerminationResult? sessionTermination;
  static const Duration _sessionWriteDrainLimit = Duration(seconds: 10);
  static const Duration _sessionClearLimit = Duration(seconds: 30);

  bool _sessionLive(AuthSession session) =>
      identical(session, _issuedSession) ||
      _outlivesItsAccess(session) ||
      session.expiresAt.isAfter(DateTime.now());

  /// Native code renews the access of [session], which then no longer dates
  /// its end. A personal session it has not described yet (the answer to its
  /// conversion failed) may be one: native code is asked before that access
  /// serves ([_accessDueForRenewal]), and the server judges the rest.
  bool _outlivesItsAccess(AuthSession session) {
    final SessionIdentity identity = _identityOf(session)!;
    return identity.renewal == AccessRenewal.renewable ||
        (_personalSession && _mayOutliveItsAccess(identity));
  }

  late final _sessionRenewals = SessionRenewals(
    _renewalStore,
    preparedWait: VpnDeviceDoubt._doubtWait,
  );
  static const Duration _accessRenewalMargin = Duration(minutes: 5);

  SessionIdentity? _identityOf(AuthSession? session) =>
      _sessionRenewals.identityOf(session);

  SessionRenewalStore? get _renewalStore => _sessionStore is SessionRenewalStore
      ? _sessionStore as SessionRenewalStore
      : null;

  /// Neither a guest nor a restricted Play session: those keep their own
  /// resume path and are never converted.
  bool get _personalSession {
    final UserProfile? value = profile;
    return value != null && !value.isGuest && !value.profileRedacted;
  }

  static bool _accessExpiring(AuthSession session) =>
      !session.expiresAt.isAfter(DateTime.now().add(_accessRenewalMargin));

  /// The session [operation] began in goes on: a guest token renewal replaces
  /// that operation, not its lineage. The user's own stop outlives it.
  bool _sameSession(SessionOperation operation) =>
      _currentLineage(operation.lineage);

  bool _currentLineage(Object lineage) =>
      _sessionOperation.isCurrent &&
      identical(lineage, _sessionOperation.lineage);

  // Opens the scope of a new admission, without the expiry of a previous end
  // (a guest token renewal continues its lineage instead). The caller first
  // retires the scope it replaces, if that one is still live.
  void _openSessionScope() {
    _sessionOperation = SessionOperation();
    _ending.expired = false;
  }

  // The server's session is kept although the device clock already places its
  // end in the past (C4-04). A later launch would judge the stored copy
  // expired, so the user is told how to keep it.
  void _noticeClockAhead(AuthSession session) {
    if (identical(session, _issuedSession) &&
        !session.expiresAt.isAfter(DateTime.now())) {
      _clockAheadSession = session;
      notice = _controllerNotice('device_clock_ahead');
    }
  }

  Future<T> _sessionWrite<T>(
    SessionOperation operation,
    Future<T> Function() write, {
    _MigrationContext? migrationContext,
    _IdentityOperation? identityContext,
    IpActivationAttempt? networkAttempt,
  }) {
    void check() {
      operation.check();
      migrationContext?.check();
      identityContext?.check();
      networkAttempt?.check();
    }

    final Future<T> result = ConnectionTiming.measure(
      'storage.session_queue_write',
      () => _sessionWrites.then((_) {
        ConnectionTiming.event('storage.session_queue_acquired');
        check();
        return ConnectionTiming.measure(
          'storage.session_write',
          () => _stored(write, check: check),
        );
      }),
    );
    _sessionWrites = result.then<void>(
      (_) {},
      onError: (Object _, StackTrace _) {},
    );
    return result;
  }

  /// Writes to the storage, and again once it is over a refusal of a moment.
  /// [check] throws when nobody wants that write any more: a session ended or
  /// a choice made anew during a pause is never written over.
  Future<T> _stored<T>(
    Future<T> Function() write, {
    required void Function() check,
  }) => _storage.run(
    write,
    refused: (error) => error is NativeVpnException && error.isStorageRefusal,
    check: check,
  );

  /// [_stored], for work that native code always answers, with the [refusal]
  /// of the storage if it met one: asked again, it starts from there.
  Future<T> _storedInSteps<T>(
    Future<T> Function() work, {
    required String? Function(T answer) refusal,
    required void Function() check,
  }) async {
    late T answer;
    try {
      return await _stored(() async {
        answer = await work();
        final String? code = refusal(answer);
        if (code != null) throw _RefusedStep(code);
        return answer;
      }, check: check);
    } on _RefusedStep {
      return answer;
    }
  }

  late final StorageRetry _storage = StorageRetry(
    delay: _migrationDelay,
    clock: _storageClock,
  );

  ThemeMode themeMode = ThemeMode.system;
  Locale? locale;

  /// The saved protocol choice. Only this choice is persisted; a location
  /// change never rewrites it from the engine of the running tunnel.
  ProtocolPreference protocolPreference = ProtocolPreference.automatic;

  /// The first engine to try. The runtime reports which engine succeeded.
  VpnProtocol get selectedProtocol => protocolPreference.engine;
  VpnRuntimeState get tunnelState => _tunnelState;
  set tunnelState(VpnRuntimeState state) {
    _renewConnectionsFor(state);
    _tunnelState = state;
  }

  VpnRuntimeState _tunnelState = const VpnRuntimeState(
    phase: VpnRuntimePhase.idle,
  );

  /// The tunnel state the kept connections to the API were last renewed for.
  VpnRuntimeState _connectionsState = const VpnRuntimeState(
    phase: VpnRuntimePhase.idle,
  );
  final _catalogue = LocationCatalogue<AppNotice>();
  final _devices = PublishedList<DeviceList, AppNotice>(
    const DeviceList(limit: 2, devices: <VpnDevice>[]),
  );

  List<Location> get locations => _catalogue.value;
  set locations(List<Location> value) => _catalogue.value = value;
  Location? get selectedLocation => _catalogue.selected;
  set selectedLocation(Location? value) => _catalogue.selected = value;
  DeviceList get deviceList => _devices.value;
  set deviceList(DeviceList value) => _devices.value = value;

  bool get isLoadingLocations => _catalogue.loading;
  set isLoadingLocations(bool value) => _catalogue.loading = value;

  // Connect may overtake a slow startup or background request once. As soon
  // as either answer supplies a destination, the next tap can use it.
  ListRead? _connectCatalogueRead;
  bool get isFindingLocation =>
      selectedLocation == null && _connectCatalogueRead?.current == true;

  bool get isLoadingDevices => _devices.loading;
  set isLoadingDevices(bool value) => _devices.loading = value;

  // Why the last read of the profile failed, if it did.
  ApiFailure? _profileReadFailure;
  UserProfile? _profile;
  UserProfile? get profile => _profile;

  /// Every read, admission or conversion of an account ends here. One that
  /// opens the VPN has what a refused connection asked the user for.
  set profile(UserProfile? value) {
    _profile = value;
    if (value?.canUseVpn == true && _refusedByAccount) notice = null;
  }

  AuthSession? _currentSession;
  AuthSession? get _session => _currentSession;

  /// Whatever opened [value], this app holds it from here on: only its end
  /// closes it at the server ([_logoutUnlessAdopted]).
  set _session(AuthSession? value) {
    _currentSession = value;
    _sessionRenewals.markAdopted(value);
  }

  Object? _amneziaRenewalLineage;

  /// [locationId]: the only one that refused, or null for the whole account.
  ({Object lineage, DateTime deadline, ApiFailure error, String? locationId})?
  _amneziaRetry;
  SessionOperation? _amneziaActivation;
  String? _currentDeviceId;
  int _deviceEpoch = 0;
  String? get currentDeviceId => _currentDeviceId;
  set currentDeviceId(String? value) {
    if (value != _currentDeviceId) {
      _deviceEpoch++;
      _resetMigration();
      _forgetRevocation();
    }
    _currentDeviceId = value;
  }

  _MigrationContext? _migrationContext;
  _MigrationContext? _migrationStartRequest;
  // The follow of a pending migration that a running tunnel held at the
  // account's restoration or a guest renewal, or that ended on a request the
  // network lost, and that migration's id ([_followMigrationHeldByTunnel]).
  ({_MigrationContext context, String migrationId})? _heldMigrationFollow;
  // A result is meaningful only for the identity that received it. A native
  // event may complete a cleanup before the call that requested it returns.
  ({_IdentityOperation scope, OpenVpnRevocationResult result})? _revocation;
  Future<void>? _revocationTask;
  final _completedRevocations = <(String, String, String)>{};

  OpenVpnRevocationResult? get openVpnRevocation =>
      _revocation?.scope.isCurrent == true ? _revocation?.result : null;

  static (String, String, String) _revocationKey(
    OpenVpnRevocationResult result,
  ) => (result.accountId, result.deviceId, result.csrSha256);

  void _forgetRevocation() {
    _revocation = null;
    _revocationTask = null;
  }

  void _bindRevocation(String? device, OpenVpnRevocationResult? result) {
    _revocation = result == null || result.stale || result.isComplete
        ? null
        : (scope: _identityScope(device), result: result);
  }

  /// The account, its session (whatever renewal of its access token is
  /// current) and its device binding are still the given ones.
  bool _identityIs(
    String? account,
    SessionIdentity? session,
    String? deviceId,
    int deviceEpoch,
  ) =>
      profile?.userId == account &&
      identical(_identityOf(_session), session) &&
      currentDeviceId == deviceId &&
      _deviceEpoch == deviceEpoch;

  _IdentityOperation _identityScope(
    String? deviceId, {
    _MigrationContext? migrationContext,
  }) {
    final operation = _sessionOperation;
    final account = profile?.userId;
    final session = _identityOf(_session);
    final epoch = _deviceEpoch;
    return _IdentityOperation(
      operation,
      () =>
          account != null &&
          _identityIs(account, session, deviceId, epoch) &&
          (migrationContext?.isCurrent ?? true),
    );
  }

  Future<void> retryOpenVpnRevocation() async {
    if (isIdentityBusy) return;
    final result = openVpnRevocation;
    final context = _revocation?.scope;
    if (result == null || context == null || result.inProgress) return;
    final owner = _work.beginIdentity();
    try {
      await _cleanOpenVpnRevocation(context, result);
    } on SessionOperationCancelled {
      // The replacing session or device owns subsequent UI and cleanup.
    } finally {
      if (_work.releaseIdentity(owner)) {
        if (context.isCurrent) notifyListeners();
      }
    }
  }

  Future<void> _cleanOpenVpnRevocation(
    _IdentityOperation context,
    OpenVpnRevocationResult target,
  ) {
    context.check();
    if (_revocationTask case final pending?) return pending;
    final done = Completer<void>();
    _revocationTask = done.future;
    final key = _revocationKey(target);
    _revocation = (scope: context, result: target.waiting());
    notice = null;
    notifyListeners();
    unawaited(() async {
      try {
        context.check();
        final result = await _storedInSteps(
          () => _tunnel.cleanRevokedOpenVpnIdentity(
            accountId: target.accountId,
            deviceId: target.deviceId,
            csrSha256: target.csrSha256,
          ),
          refusal: (answer) => answer.storageError,
          check: context.check,
        );
        context.check();
        if (_revocationKey(result) != key) {
          throw const NativeVpnException('invalid_arguments');
        }
        if (result.stale || result.isComplete) {
          _completedRevocations.add(key);
          _revocation = null;
          if (result.isComplete) {
            notice = const AppNotice(
              titleKey: 'openvpnCleanup.title',
              messageKey: 'openvpnCleanup.complete',
              kind: AppNoticeKind.success,
            );
          }
        } else if (!_completedRevocations.contains(key)) {
          _revocation = (scope: _revocation?.scope ?? context, result: result);
        }
        done.complete();
      } catch (error, stack) {
        if (!context.isCurrent) {
          done.completeError(const SessionOperationCancelled(), stack);
          return;
        }
        // Android can publish completion before the method reply fails.
        if (!_completedRevocations.contains(key)) {
          final failed = OpenVpnRevocationResult(
            accountId: target.accountId,
            deviceId: target.deviceId,
            csrSha256: target.csrSha256,
            tunnelStopped: _revocation?.result.tunnelStopped ?? false,
            storageError: 'openvpn_identity_clear_failed',
          );
          _revocation = (scope: _revocation?.scope ?? context, result: failed);
        }
        done.complete();
      } finally {
        // Released even when its scope ended without a device or session
        // change (a cancelled migration): a later cleanup must not join it.
        if (identical(_revocationTask, done.future)) {
          _revocationTask = null;
          if (context.isCurrent) notifyListeners();
        }
      }
    }());
    return done.future;
  }

  IpActivationAttempt _networkAttempt() {
    final epoch = _work.nextNetworkAttempt();
    final operation = _sessionOperation;
    final account = profile?.userId;
    final session = _identityOf(_session);
    final location = selectedLocation?.id;
    final preference = protocolPreference;
    final locationChange = _locationChangeOperation;
    return IpActivationAttempt(
      deviceId: currentDeviceId,
      deviceEpoch: _deviceEpoch,
      matches: (attempt) =>
          (locationChange?.isCurrent ?? true) &&
          !_disposed &&
          operation.isCurrent &&
          epoch == _work.networkEpoch &&
          location == selectedLocation?.id &&
          preference == protocolPreference &&
          _identityIs(account, session, attempt.deviceId, attempt.deviceEpoch),
    );
  }

  /// Whether the servers were read: only AmneziaWG needs their answer.
  Future<bool> _refreshIpCapability(
    IpActivationAttempt attempt,
    String locationId, {
    bool amnezia = false,
  }) => ConnectionTiming.measure('prepare.capabilities', () async {
    attempt.check();
    final read = _catalogue.begin(_sessionOperation);
    final snapshot = _catalogue.snapshot;
    notifyListeners();
    try {
      // The first request of a change of location, just after its tunnel
      // stopped. Lost, it ended an AmneziaWG change for good and cost the
      // other protocols their IPv6 (VM campaign of 14/12, D3).
      final received = await _readLocations(
        check: attempt.check,
        afterStop: true,
      );
      attempt.check();
      final offered = received
          .where((item) => item.id == locationId)
          .firstOrNull;
      if (read.current) {
        _catalogue.publish(received, snapshot);
        // Keep the selected row in sync with what this location now offers.
        if (offered != null &&
            (amnezia || selectedLocation?.id == locationId)) {
          selectedLocation = offered;
        }
      }
      // The attempt still uses its own response when a newer catalogue owns
      // the visible list.
      if (amnezia) {
        if (offered == null || !offered.supports(VpnProtocol.amneziaWg)) {
          throw const _ControllerFailure('protocol_unavailable_at_location');
        }
        attempt.requestIpv6 = offered.supportsAmneziaIpv6;
      } else {
        attempt.requestIpv6 = offered?.supportsIpv6 ?? false;
      }
      return true;
    } on _CatalogueDeferred {
      attempt.check();
      if (amnezia) rethrow;
    } on ApiFailure {
      attempt.check();
      if (amnezia) {
        // A delay on this public read says nothing about the profile or
        // access token, even on the first attempt that received it.
        if (_catalogueDeferral case final held?) throw held;
        rethrow;
      }
    } finally {
      if (read.finish()) notifyListeners();
    }
    // Omission preserves an existing device's family choice on the server.
    attempt.requestIpv6 = false;
    return false;
  });

  /// The latest catalogue published says [locationId] no longer offers
  /// [protocol]: nothing is stopped, released or moved for it. A location it
  /// only omits, for a moment, and a catalogue that could not be read refuse
  /// nothing: the server decides.
  void _checkProtocolOffered(String locationId, VpnProtocol protocol) {
    if (locations.any(
      (offered) => offered.id == locationId && !offered.supports(protocol),
    )) {
      throw const _ControllerFailure('protocol_unavailable_at_location');
    }
  }

  /// As a tunnel stops, Android destroys the sockets of the VPN's network,
  /// and for a moment a new connection still leaves by it: a request sent
  /// then dies before it reaches the API. For a few seconds after a stop,
  /// an idempotent request the network dropped is sent again once the
  /// network has settled. A timeout is never waited for twice. A request
  /// that is not [repeatable] is sent again only if it never left. A refusal
  /// that holds for a moment is asked again too ([_resendPassingRefusal]).
  /// [directRead] marks only a read sent without waiting for any preparation.
  Future<T> _resendAfterTunnelStop<T>(
    Future<T> Function() send, {
    required void Function() check,
    bool repeatable = true,
    bool directRead = false,
    bool openVpnRenewal = false,
    _RequestBudget? budget,
  }) async {
    final requests = budget ?? _RequestBudget();
    final change = _locationChangeOperation;
    final moveStop = directRead ? change?.openVpnMoveStop : null;
    while (true) {
      AuthSession? sentWith;
      try {
        return await _resendPassingRefusal(
          () {
            // A refusal can defer the next send beyond the stop window.
            sentWith = moveStop != null && _monitor.recentlyStopped(moveStop)
                ? _session
                : null;
            return send();
          },
          check: check,
          harmless: directRead,
          openVpnRenewal: openVpnRenewal,
          budget: requests,
        );
      } on ApiNetworkException catch (error) {
        check();
        final stopped = _monitor.lastStop;
        // An HTTP exchange started as the tunnel stopped may break only
        // later. Its replacement, sent outside the window, gets no retry.
        // A 401 resends the read with a new access after renewal. Its
        // actual send time is unknown here, so the first one cannot count.
        final lateLoss =
            sentWith != null &&
            identical(sentWith, _session) &&
            repeatable &&
            identical(change, _locationChangeOperation) &&
            stopped == moveStop &&
            error.code == 'network_unavailable' &&
            error.stage == 'http';
        if (requests.exhausted ||
            stopped == null ||
            (!_monitor.recentlyStopped(stopped) && !lateLoss) ||
            error.code == 'network_timeout' ||
            error.clientDefect ||
            !(repeatable || _neverSent(error))) {
          rethrow;
        }
        await _migrationDelay(_resendPauses[requests.sent - 1]);
        check();
      }
    }
  }

  static const List<Duration> _resendPauses = <Duration>[
    Duration(milliseconds: 400),
    Duration(milliseconds: 1200),
  ];

  /// The API refuses some requests only while another one ends: the same
  /// request is then sent again, twice at most, once the delay the API asks
  /// for has passed. A [harmless] request, which changes nothing or sets again
  /// what it had set, and counts in no hourly limit, is also sent again after
  /// any failure of the API or of its relay that did not take long to come.
  /// Any other refusal stands, and comes back at once. [until] ends a pause
  /// that [check] will then refuse, with the last answer of the API if need be.
  Future<T> _resendPassingRefusal<T>(
    Future<T> Function() send, {
    required void Function() check,
    bool harmless = false,
    Future<void>? until,
    bool openVpnRenewal = false,
    _RequestBudget? budget,
  }) async {
    final requests = budget ?? _RequestBudget();
    final Duration Function() clock = _storageClock ?? StorageRetry.monotonic;
    while (true) {
      final Duration since = clock();
      requests.sent++;
      try {
        return await send();
      } on ApiException catch (error) {
        if (requests.exhausted || error is _DeviceReadDeferred) rethrow;
        // A pending renewal without a delay counts towards the hourly
        // quota. Only the API can authorize another send of this CSR.
        if (openVpnRenewal &&
            error.statusCode == 409 &&
            error.code == 'openvpn_operation_pending' &&
            error.retryAfterSeconds == null) {
          rethrow;
        }
        // A relay needs fifteen seconds to say that the server behind it is
        // off: heard once, that is enough. What the API names is asked again
        // however long it held the request: it waits for its nodes itself.
        final bool quick = clock() - since <= const Duration(seconds: 5);
        final Duration? pause = _passingRefusalPause(
          error,
          requests.sent - 1,
          harmless: harmless && quick,
        );
        if (pause == null) rethrow;
        check();
        final waiting = _migrationDelay(pause);
        await (until == null ? waiting : Future.any([waiting, until]));
        check();
      }
    }
  }

  /// How long [error] holds, or null when it stands. A delay of more than a
  /// few seconds is shown rather than waited for.
  static Duration? _passingRefusalPause(
    ApiException error,
    int sent, {
    required bool harmless,
  }) {
    final int? asked = error.retryAfterSeconds;
    if (asked != null && asked > 5) return null;
    final Duration? usual = switch ((error.statusCode, error.code)) {
      // Another change of the same account holds its devices.
      (409, 'account_changed_concurrently') => _resendPauses[sent],
      // The node has not confirmed the profile yet: the same CSR gets it.
      (409, 'openvpn_operation_pending') ||
      // One of the two nodes of a migration has not confirmed its list yet.
      (503, 'target_unavailable') => const Duration(seconds: 2),
      // Named with a delay: another request holds the node, or a short
      // window of requests is full.
      (429 || 503, _) when asked != null => Duration.zero,
      // A location without room: the catalogue is read again instead.
      (503, 'capacity_unavailable') => null,
      (final int status, _) when harmless && (status == 429 || status >= 500) =>
        _resendPauses[sent],
      _ => null,
    };
    return usual == null || asked == null ? usual : Duration(seconds: asked);
  }

  /// The account that [access] opens, asked again while the API only refuses
  /// for a moment.
  Future<UserProfile> _readProfile(
    String access, {
    required void Function() check,
  }) => _resendPassingRefusal(
    () => _api.me(access),
    check: check,
    harmless: true,
  );

  // The catalogue is public. Its deadline survives a change of session,
  // including the admission that triggers a reload just after startup.
  _ApiWait? _catalogueRetryAt;

  _CatalogueDeferred? get _catalogueDeferral {
    final until = _catalogueRetryAt;
    if (until == null) return null;
    final left = until.left(_monotonicNow());
    return left > Duration.zero ? _CatalogueDeferred(left) : null;
  }

  Future<List<Location>> _readLocations({
    required void Function() check,
    bool afterStop = false,
  }) {
    Future<List<Location>> send() async {
      if (_catalogueDeferral case final held?) throw held;
      try {
        return await _api.locations();
      } on ApiException catch (error) {
        final seconds = error.retryAfterSeconds ?? 0;
        if (seconds > 0) {
          final asked = Duration(seconds: seconds);
          // A concurrent answer cannot shorten a delay already announced.
          if (asked > (_catalogueDeferral?.remaining ?? Duration.zero)) {
            _catalogueRetryAt = _ApiWait(_monotonicNow(), asked);
          }
        }
        rethrow;
      }
    }

    return afterStop
        ? _resendAfterTunnelStop(send, check: check, directRead: true)
        : _resendPassingRefusal(send, check: check, harmless: true);
  }

  void _showIpv4Fallback(
    IpActivationAttempt attempt,
    VpnNetworkConfiguration network,
  ) {
    attempt.check();
    if (attempt.fellBack && !network.dualStack) {
      notice = const AppNotice(
        titleKey: 'network.title',
        messageKey: 'network.ipv4Fallback',
        kind: AppNoticeKind.information,
      );
    }
  }

  /// Sends the creation or renewal of this device's OpenVPN profile. Its
  /// CSR may have obtained a certificate that has expired since: the API
  /// answers 409 openvpn_renewal_expired and that CSR can never renew, so a
  /// new key is renewed once more at once. The keys may also be those of a
  /// profile the API no longer has ([_outlivesOpenVpnProfile]): a new one is
  /// then created once, with new keys. The result says whether the
  /// activation renews, which a creation answered the first way then does.
  Future<({OpenVpnActivation activation, bool renewal})>
  _requestOpenVpnActivation({
    required _IdentityOperation context,
    required String accountId,
    required String deviceId,
    required String csr,
    required bool renewal,
    required IpActivationAttempt networkAttempt,
  }) async {
    void check() {
      context.check();
      networkAttempt.check();
    }

    Future<OpenVpnActivation> send(String key, bool renew) =>
        _sendOpenVpnActivation(
          context: context,
          accountId: accountId,
          deviceId: deviceId,
          csr: key,
          renewal: renew,
          networkAttempt: networkAttempt,
        );

    final bool renews;
    try {
      return (activation: await send(csr, renewal), renewal: renewal);
    } on ApiFailure catch (error) {
      context.check();
      renews =
          error.statusCode == 409 && error.code == 'openvpn_renewal_expired';
      if (!renews) {
        if (!_outlivesOpenVpnProfile(error, renewal: renewal)) rethrow;
        final int identityUse = await _tunnel.getOpenVpnIdentityUse();
        await _stored(
          () => _tunnel.clearOpenVpnIdentity(
            accountId: accountId,
            deviceId: deviceId,
            identityUse: identityUse,
          ),
          check: check,
        );
        check();
      }
    }
    final String newKey = await _stored(
      () => _tunnel.getOrCreateOpenVpnCsr(
        accountId: accountId,
        deviceId: deviceId,
        renewal: renews,
        replacePending: renews,
      ),
      check: check,
    );
    check();
    return (activation: await send(newKey, renews), renewal: renews);
  }

  /// Whether [error] refuses the OpenVPN keys kept here because the API ended
  /// their profile while this app could not erase them: its answer was lost,
  /// the app was killed, or the API ended the revocation later. It then
  /// refuses the revoked certificate its signer gives back for the same CSR,
  /// and knows no profile to renew. The device list, always read just before
  /// that request, must show none either: without that proof, nothing is
  /// erased.
  bool _outlivesOpenVpnProfile(ApiFailure error, {required bool renewal}) =>
      (error.code == 'openvpn_signer_invalid_response' ||
          (renewal && error.statusCode == 404)) &&
      currentDevice != null &&
      !_activeOpenVpn(currentDevice);

  /// The API's 429 on an OpenVPN profile request names the seconds left in
  /// its hour (six creations or renewals per device): native code keeps that
  /// deadline for Flutter and for its own renewals, and nothing is sent
  /// before it. It holds the device whatever became of the attempt: a 429
  /// that arrives after a cancellation is kept too. As for native renewals,
  /// a pending renewal with a longer delay holds this device as well.
  Future<OpenVpnActivation> _sendOpenVpnActivation({
    required _IdentityOperation context,
    required String accountId,
    required String deviceId,
    required String csr,
    required bool renewal,
    required IpActivationAttempt networkAttempt,
  }) async {
    context.check();
    final Object lineage = _sessionOperation.lineage;
    final int deviceEpoch = _deviceEpoch;
    void check() {
      networkAttempt.check();
      context.check();
    }

    Future<OpenVpnActivation> send(bool ipv6) async {
      try {
        final submit = renewal
            ? _api.renewOpenVpnProfile
            : _api.createOpenVpnProfile;
        return await _authorized(
          (access) => submit(
            token: access,
            deviceId: deviceId,
            csrPem: csr,
            requestIpv6: ipv6,
          ),
          check: check,
        );
      } on ApiFailure catch (error) {
        final int seconds = error.retryAfterSeconds ?? 0;
        final rateLimited =
            error.statusCode == 429 && error.code == 'rate_limited';
        final heldRenewal =
            renewal &&
            error.statusCode == 409 &&
            error.code == 'openvpn_operation_pending' &&
            seconds > 5;
        if ((rateLimited || heldRenewal) &&
            seconds > 0 &&
            _sessionOperation.isCurrent &&
            identical(lineage, _sessionOperation.lineage) &&
            profile?.userId == accountId &&
            currentDeviceId == deviceId &&
            _deviceEpoch == deviceEpoch) {
          await _deferOpenVpnRequests(accountId, deviceId, seconds);
        }
        rethrow;
      }
    }

    try {
      // The first request after the stop of a tunnel being reconnected
      // ([_stopTunnelInPlace]): the same CSR obtains the same certificate.
      final activation = await networkAttempt.request(
        (ipv6) => _resendAfterTunnelStop(
          () => send(ipv6),
          check: check,
          openVpnRenewal: renewal,
        ),
        checkIdentity: context.check,
      );
      context.check();
      return activation;
    } on ApiFailure catch (error) {
      context.check();
      if (error.statusCode != 409 || error.code != 'openvpn_profile_revoked') {
        rethrow;
      }
      await _cleanOpenVpnRevocation(
        context,
        OpenVpnRevocationResult(
          accountId: accountId,
          deviceId: deviceId,
          csrSha256: sha256.convert(utf8.encode(csr)).toString(),
        ),
      );
      context.check();
      throw const _OpenVpnRevocationHandled();
    }
  }

  /// A failed native write only loses the deadline: the API's next refusal
  /// names the time left again.
  Future<void> _deferOpenVpnRequests(
    String accountId,
    String deviceId,
    int seconds,
  ) async {
    try {
      await _tunnel.deferOpenVpnProfileRequests(
        accountId: accountId,
        deviceId: deviceId,
        retryAfterSeconds: seconds,
      );
    } catch (_) {}
  }

  /// The API's 429 still holds this device: shown as that refusal, with the
  /// time left, and nothing is sent.
  static ApiException _openVpnRequestsHeld(int seconds) => ApiException(
    statusCode: 429,
    errorCode: 'rate_limited',
    retryAfterSeconds: seconds,
  );

  /// Refuses, as [_openVpnRequestsHeld], a connection this device already
  /// knows it cannot make: read before anything is stopped, released or
  /// moved for it.
  Future<void> _checkOpenVpnRequestDelay(
    String accountId,
    String deviceId,
  ) async {
    final OpenVpnCertificateStatus status = await _tunnel
        .getOpenVpnCertificateStatus(accountId: accountId, deviceId: deviceId);
    if (status.retryAfterSeconds case final int wait) {
      throw _openVpnRequestsHeld(wait);
    }
  }

  final _work = ConnectionWork();
  _LocationChangeOperation? _locationChangeOperation;
  bool get isIdentityBusy => _work.identityBusy;

  DeviceLocationMigration? get locationMigration {
    final _MigrationContext? context = _migrationContext;
    return context != null && context.isCurrent ? context.value : null;
  }

  ConnectionOwner _beginConnectionWork({bool followsMigration = false}) {
    final owner = _work.begin(tunnelState, followsMigration: followsMigration);
    if (_connectionPreference == ProtocolPreference.automatic) {
      _stealth?.hurry();
    }
    _announceAppRequest(true);
    return owner;
  }

  /// Tells native code that connection work of the application begins or
  /// ends, for the quick tile: between the stop of a tunnel and the command
  /// that starts the next one (a change of location or of protocol), it
  /// would offer the profile being replaced. Calls leave in order and their
  /// answers are not awaited: a tile that could not be told changes nothing
  /// here.
  void _announceAppRequest(bool pending) {
    if (!_work.updateAnnouncement(pending)) return;
    final VpnTunnelGateway tunnel = _tunnel;
    if (tunnel is! VpnAppRequestGateway) return;
    unawaited(
      (tunnel as VpnAppRequestGateway)
          .setAppRequest(pending: pending)
          .then<void>((_) {}, onError: (Object _) {}),
    );
  }

  // The only place connection work ends: its owner and the public flag are
  // released together.
  void _releaseConnectionWork() {
    _amneziaActivation?.invalidate();
    _amneziaActivation = null;
    _work.release();
    // A change of location still connecting says itself when it ends.
    if (_locationChangeOperation?.connecting != true) {
      _announceAppRequest(false);
    }
    _selectTiedLocation();
    // Native code says `connected` before it answers the start: a tunnel
    // proven during this work had its stealth entries left to now, when
    // they are past their refresh date (never during a disconnection).
    if (tunnelState.phase == VpnRuntimePhase.connected && !isDisconnecting) {
      _refreshStealthAfterConnection();
    }
  }

  void _resetMigration() {
    final _MigrationContext? previous = _migrationContext;
    previous?.invalidate();
    _migrationContext = null;
    _heldMigrationFollow = null;
    if (previous?.connectionOwner != null &&
        identical(previous!.connectionOwner, _work.owner)) {
      _releaseConnectionWork();
    }
  }

  _MigrationContext _migrationScope() {
    _sessionOperation.check();
    final String? userId = profile?.userId;
    final SessionIdentity? identity = _identityOf(_session);
    if (userId == null || identity == null) {
      throw const SessionOperationCancelled();
    }
    final _MigrationContext? existing = _migrationContext;
    if (existing != null && existing.isCurrent) return existing;
    _resetMigration();
    final String? deviceId = currentDeviceId;
    final int deviceEpoch = _deviceEpoch;
    final SessionOperation session = _sessionOperation;
    final locationChange = _locationChangeOperation?.isCurrent == true
        ? _locationChangeOperation
        : null;
    return _migrationContext = _MigrationContext(
      session: _sessionOperation,
      userId: userId,
      identity: identity,
      deviceId: deviceId,
      matchesAccount: () =>
          !_disposed &&
          identical(session, _sessionOperation) &&
          _identityIs(userId, identity, deviceId, deviceEpoch),
      matches: () =>
          (locationChange?.isCurrent ?? true) &&
          profile?.userId == userId &&
          identical(_identityOf(_session), identity) &&
          currentDeviceId == deviceId,
    );
  }

  AppNotice? notice;
  // The notice the last connection request, stop or tunnel error left.
  AppNotice? _connectionNotice;
  // Moves each time the user or the end of a session gives a request up.
  int _requestsGivenUp = 0;

  /// Why the last thing asked of the VPN did not happen, as long as its
  /// notice is shown: the status card says it, next to the button pressed.
  /// Any other notice (a device, the catalogue, a setting) is not its reason.
  AppNotice? get connectionFailure {
    final AppNotice? shown = notice;
    final AppNotice? reason = _connectionNotice;
    return shown != null &&
            reason != null &&
            (identical(shown, reason) ||
                identical(_refinedNotices[shown], reason)) &&
            // A step of a start that goes on, never why one stopped.
            shown.messageKey != 'network.ipv4Fallback' &&
            // About the session a connection may renew first, and kept across
            // attempts ([_clearNoticeForAttempt]).
            shown.arguments['code'] != 'device_clock_ahead'
        ? shown
        : null;
  }

  /// The account itself refused that connection: no subscription, an address
  /// to confirm, or a profile awaited in vain. A guest session that could not
  /// be renewed says so with the same title, until one is delivered.
  bool get _refusedByAccount {
    final AppNotice? reason = connectionFailure;
    return reason != null &&
        !_guestMessages.owns(reason) &&
        (reason.titleKey == 'billing.title' ||
            const {
              'subscription_required',
              'email_verification_required',
            }.contains(reason.arguments['code']));
  }

  /// Keeps the notice [request] sets as the reason of that connection. One
  /// that was already shown belongs to something else, and so does what is
  /// told while a tunnel starts, or once the request was given up: that one
  /// ends late, and says nothing of its own.
  Future<T> _explained<T>(Future<T> Function() request) async {
    final AppNotice? before = notice;
    final int givenUp = _requestsGivenUp;
    final bool active = isTunnelActive;
    final DateTime? since = tunnelState.connectedAt;
    final T result = await request();
    if (!_disposed &&
        givenUp == _requestsGivenUp &&
        !identical(notice, before)) {
      final bool started =
          isTunnelActive && (!active || tunnelState.connectedAt != since);
      _connectionNotice = started ? null : notice;
      notifyListeners();
    }
    return result;
  }

  bool isInitializing = true;

  /// Startup has nothing to propose yet. A silent service prolongs it, not
  /// this, once a tunnel can start without it ([offlinePreparedTarget]).
  bool get isStartupHeld => isInitializing && _startupHeld;
  bool _startupHeld = true;
  // The authentication attempt in flight, if any: its owner is the attempt.
  Object? _authenticationOwner;
  int _authenticationGeneration = 0;
  bool get _isAuthenticating => _authenticationOwner != null;
  bool get isAuthenticating =>
      _isAuthenticating || _googleAuth.hasPendingIntent;
  // For tests: true marks an attempt no request of this controller owns
  // (a real attempt in flight keeps its ownership); false ends any attempt.
  set isAuthenticating(bool value) =>
      _authenticationOwner = value ? _authenticationOwner ?? Object() : null;

  Object _beginAuthentication() {
    final owner = Object();
    _authenticationGeneration++;
    _authenticationOwner = owner;
    return owner;
  }

  bool _ownsAuthentication(Object owner) =>
      !_disposed && identical(_authenticationOwner, owner);

  void _finishAuthentication(Object owner) {
    if (!_ownsAuthentication(owner)) return;
    _authenticationOwner = null;
  }

  bool get isConnecting => _work.connecting;
  set isConnecting(bool value) => _work.connecting = value;
  bool get isRevoking => _work.revoking;
  bool mayNeedEmailVerification = false;

  bool get isRestoringAccount => _restoration.busy;
  bool get hasPendingAccountRestoration =>
      (_session != null || _restoration.pending) && !isSignedIn;
  bool get isSignedIn =>
      _session != null && profile != null && !isRestoringAccount;
  bool get canShowHome =>
      isSignedIn &&
      (profile?.isGuest == false || _guestAccount.hasHome(profile?.userId));
  String? get token => _session?.accessToken;

  /// Opaque identity of the current session. A renewal of its access token
  /// keeps it; any other session, even with an equal token, has another one.
  Object? get sessionIdentity => _identityOf(_session);
  bool get isTunnelActive =>
      tunnelState.phase != VpnRuntimePhase.idle &&
      tunnelState.phase != VpnRuntimePhase.error;
  bool get isConnected => tunnelState.phase == VpnRuntimePhase.connected;
  bool get isDisconnecting => _work.disconnecting;
  bool get isStartingLocationMigration =>
      _migrationStartRequest?.isAccountCurrent ?? false;
  bool get canSelectProtocol =>
      !isInitializing && !isRestoringAccount && _connectionSettled;

  /// A running tunnel can be changed when no other operation owns its
  /// identity or destination. Revocation is itself an identity mutation.
  bool _tunnelWorkIdle({_LocationChangeOperation? except}) =>
      !_disposed &&
      !isAuthenticating &&
      !isConnecting &&
      identical(_locationChangeOperation, except) &&
      !isIdentityBusy &&
      !isDisconnecting &&
      !isLocationMigrationLocked;

  bool get _connectionSettled => _tunnelWorkIdle() && !isTunnelActive;

  bool get canCancelConnectionAttempt =>
      !_disposed &&
      _sessionOperation.isCurrent &&
      !isDisconnecting &&
      (isConnecting ||
          isChangingLocation ||
          tunnelState.phase == VpnRuntimePhase.authorizing ||
          tunnelState.phase == VpnRuntimePhase.preparing ||
          tunnelState.phase == VpnRuntimePhase.connecting);

  /// The phase the connection card shows. Native code reports its first phase
  /// only once the API and identity steps are done (up to seconds with
  /// OpenVPN), while the button already offers Cancel. Until then an attempt
  /// this controller started shows « Préparation » instead of a stale
  /// « Déconnecté » or the previous attempt's error. Any phase native code
  /// reports wins, so the card never claims a tunnel it has not reported.
  VpnRuntimePhase get presentedTunnelPhase {
    final VpnRuntimePhase phase = tunnelState.phase;
    if (!canCancelConnectionAttempt) return phase;
    return _work.preparing(tunnelState, changingLocation: isChangingLocation)
        ? VpnRuntimePhase.preparing
        : phase;
  }

  // An error the controller records for its own failed step leaves no tunnel
  // only when the state it replaces had none: nothing ran, or an error had
  // left none. A tunnel connected, starting or stopping (a failure before
  // its stop, a stop refused or unconfirmed) may still run.
  static bool _leavesNoTunnel(VpnRuntimeState replaced) =>
      replaced.phase == VpnRuntimePhase.idle ||
      (replaced.phase == VpnRuntimePhase.error && replaced.noTunnelLeft);

  // An error the controller records for its own failed step keeps the VPN
  // host native code said it kept without a tunnel: the step stopped nothing
  // (its own error, or native code's, published just before with that host).
  static bool _keepsHostWithoutTunnel(VpnRuntimeState replaced) =>
      replaced.phase == VpnRuntimePhase.error && replaced.hostWithoutTunnel;

  bool get isLocationMigrationPending =>
      locationMigration?.status.isPending ?? false;
  bool get isLocationMigrationLocked =>
      locationMigration != null || isStartingLocationMigration;
  VpnSystemProtectionGateway? get _systemGateway =>
      _tunnel is VpnSystemProtectionGateway
      ? _tunnel as VpnSystemProtectionGateway
      : null;
  bool get supportsSystemProtectionSettings => _systemGateway != null;

  /// Android's VPN settings could not open during this controller's life (a
  /// device without them, as some Android TV builds are): « Se déconnecter »
  /// then stops the tunnel in the app (requestUserDisconnect), and the hint
  /// that sends that stop to those settings is no longer shown.
  bool get vpnSettingsUnavailable => _vpnSettingsUnavailable;

  /// An error native code published while one of its VPN hosts runs without
  /// a tunnel of this app ([VpnRuntimeState.hostWithoutTunnel]): « Se
  /// déconnecter » is offered beside « Se connecter » (home), on the startup
  /// and account restoration pages and on the welcome page without an account,
  /// and native code decides that stop (requestUserDisconnect): in the app on
  /// Android 10+, in Android's VPN settings on Android 8 and 9 (in the app
  /// where they cannot open). Never for an error that left no host of this app.
  bool get canStopHostWithoutTunnel =>
      supportsSystemProtectionSettings &&
      tunnelState.phase == VpnRuntimePhase.error &&
      tunnelState.hostWithoutTunnel;

  /// A dismissed error notice is not confirmation that the tunnel was released.
  bool get errorMayHaveTunnel =>
      tunnelState.phase == VpnRuntimePhase.error && !tunnelState.noTunnelLeft;

  AppNotice? get unconfirmedStop {
    if (!errorMayHaveTunnel) return null;
    final code = tunnelState.messageCode;
    if (code != 'openvpn_stop_timeout' &&
        code != 'wireguard_stop_timeout' &&
        code != 'tunnel_stop_timeout') {
      return null;
    }
    return _nativeNotice(code!, protocol: tunnelState.protocol, record: false);
  }

  SystemVpnProtection get systemProtection => tunnelState.systemProtection;

  Location? get activeDeviceLocation => currentDevice?.location;

  /// The loaded catalogue does not list the selected location, kept as the
  /// one of this device or of a refused attempt: shown as unavailable.
  bool get selectedLocationUnlisted =>
      _catalogue.loaded &&
      selectedLocation != null &&
      !locations.any((location) => location.id == selectedLocation!.id);

  VpnDevice? get currentDevice => currentDeviceId == null
      ? null
      : deviceList.devices.cast<VpnDevice?>().firstWhere(
          (VpnDevice? device) => device?.deviceId == currentDeviceId,
          orElse: () => null,
        );

  Future<void> initialize() async {
    final SessionOperation operation = _sessionOperation;
    isInitializing = _startupHeld = true;
    notifyListeners();
    try {
      unawaited(_initializeDiagnostics());
      unawaited(loadExcludedApps());
      // A late list is still accepted. Editing stays disabled until it arrives.
      unawaited(reloadFavoriteLocations());
      operation.check();
      final savedLocation = await _restoreStartupPreferences(operation);
      operation.check();

      // A native event received while the initial snapshot was in flight
      // already describes a newer tunnel, as on a foreground resume.
      final revision = _work.revision;
      final restoredState = await _safe(_tunnel.getState());
      operation.check();
      if (revision == _work.revision && restoredState != null) {
        // The last event of an end started by another engine may have
        // been missed. Its fresh snapshot supersedes the earlier progress.
        final ending = restoredState.sessionTermination;
        if (ending != null &&
            sessionTermination != null &&
            _ending.task == null) {
          _applySessionTermination(ending);
        }
        tunnelState = restoredState;
      }
      if (_tunnel is AmneziaNativeGateway) {
        await _safe<bool>(_amneziaEngineLinked());
        operation.check();
      }
      unawaited(refreshSystemProtection());
      // While an end is pending, _onTunnelState publishes it separately
      // and deliberately leaves the last displayed tunnel untouched.
      final pending = sessionTermination ?? tunnelState.sessionTermination;
      _ending.expired |= pending?.sessionExpired ?? false;
      if (pending != null && !pending.isComplete) {
        sessionTermination = pending;
        // Joining a native end adds no intent of its own: an expiry stays an
        // expiry, and only a voluntary request already made revokes recovery.
        if (pending.inProgress) {
          await _terminateSession(
            cause: pending.sessionExpired
                ? SessionEndCause.expired
                : SessionEndCause.abandoned,
          );
        }
        return;
      }
      _syncTunnelMetricsTimer();
      // Nor the tunnel just read, which that page shows and can stop.
      notifyListeners();
      // The public catalogue is requested before the stored account and
      // published after it, so that it overwrites nothing the account chose.
      final Future<void> Function() publishCatalogue = _startStartupCatalogue(
        savedLocation,
      );
      try {
        if (!await _restoreStoredSession(operation)) return;
      } finally {
        if (_unreadUiPreferences.isNotEmpty) await _rereadUiPreferences();
        final Future<void> published = publishCatalogue();
        // The welcome page shows no server: only an account waits for them.
        if (_session != null) {
          await published.timeout(VpnDeviceDoubt._doubtWait, onTimeout: () {});
        }
      }
      if (_session == null && pending?.isComplete == true && _ending.expired) {
        _showSessionExpiredNotice();
      }
      // A native error raised while the app was closed is shown once, after
      // the startup notices: none of them can hide it for good. That of a
      // start asked for meanwhile was told then, and may have been closed.
      if (_connectionNotice == null) _noticeNativeError(tunnelState);
      _noticeUnreadChoices();
      // The stealth mode was read once the restored account was admitted.
    } on SessionOperationCancelled {
      // The shared session termination already owns the UI.
    } finally {
      // A guest token renewed meanwhile replaces the operation, not the
      // session this startup restored.
      if (_sessionOperation.isCurrent &&
          identical(_sessionOperation.lineage, operation.lineage)) {
        isInitializing = false;
        notifyListeners();
        _retryThroughOfflineTunnel();
      }
    }
  }

  Future<void> setLocale(Locale? value) async {
    final Locale? normalized = _supportedLocale(value?.toLanguageTag());
    locale = normalized;
    await _persistUiPreference(
      'locale',
      () => _preferences.writeLocale(normalized?.toLanguageTag()),
    );
    await _syncNotificationLocale();
    notifyListeners();
  }

  Locale? _supportedLocale(String? value) => AppLanguages.parse(value);

  Future<void> _syncNotificationLocale() async {
    final VpnNotificationLocaleGateway? localized =
        _tunnel is VpnNotificationLocaleGateway
        ? _tunnel as VpnNotificationLocaleGateway
        : null;
    if (localized != null) {
      await _safe<void>(
        localized.setNotificationLocale(locale?.toLanguageTag()),
      );
    }
  }

  /// Clears the notice shown if it is [outdated], or what the state of the
  /// networks made of it since.
  void _withdrawNotice(AppNotice? outdated) {
    final AppNotice? shown = notice;
    if (outdated != null &&
        shown != null &&
        (identical(shown, outdated) ||
            identical(_refinedNotices[shown], outdated))) {
      notice = null;
    }
  }

  /// A [quiet] reload never posts its failure in the shared notice slot: a
  /// native error or a restoration notice shown there is not replaced by a
  /// background failure.
  Future<void> refreshLocations({
    String? savedLocation,
    bool notify = true,
    bool quiet = false,
    bool keepSelection = false,
    bool forConnection = false,
  }) async {
    final SessionOperation operation = _sessionOperation;
    if (_disposed || !operation.isCurrent) return;
    if (forConnection && isFindingLocation) return;
    final wasEmpty = !_catalogue.loaded;
    final read = _catalogue.begin(operation);
    if (forConnection) _connectCatalogueRead = read;
    final snapshot = _catalogue.snapshot;
    if (notify) notifyListeners();
    try {
      final received = await _readLocations(check: read.check);
      if (!_fillsCatalogue(read, operation)) return;
      // Do not lose a usable answer from the request Connect overtook.
      if (forConnection && received.isEmpty && _catalogue.loaded) return;
      _publishLocations(
        received,
        snapshot,
        savedLocation: savedLocation,
        keepSelection:
            keepSelection || isConnecting || isLocationMigrationLocked,
      );
      if (forConnection && !quiet && read.current && !_catalogue.loaded) {
        notice = AppNotice(
          titleKey: 'locations.emptyTitle',
          messageKey: 'locations.emptyHint',
        );
        _catalogue.failed(notice);
      }
      if (!read.current) notifyListeners();
    } on SessionOperationCancelled {
      // A newer catalogue, or another session, took over during a pause.
    } on _CatalogueDeferred catch (held) {
      if (read.current && !quiet && !(wasEmpty && _catalogue.loaded)) {
        _catalogue.failed(notice = held.notice);
      }
    } on ApiFailure catch (error) {
      // The answer it overtook may have brought the servers meanwhile.
      final served = wasEmpty && _catalogue.loaded;
      if (read.current && !quiet && !served) {
        _setApiFailureNotice(error);
        _catalogue.failed(notice);
      }
    } finally {
      if (identical(_connectCatalogueRead, read)) _connectCatalogueRead = null;
      if (read.finish() && notify) notifyListeners();
    }
  }

  /// The latest request publishes its answer. One that a tap on Connect
  /// overtook still does while no server is known.
  bool _fillsCatalogue(ListRead read, SessionOperation operation) =>
      read.current ||
      (!_catalogue.loaded && selectedLocation == null && operation.isCurrent);

  void _publishLocations(
    List<Location> received,
    CatalogueSnapshot snapshot, {
    required String? savedLocation,
    required bool keepSelection,
  }) {
    _catalogue.publish(received, snapshot);
    if (_catalogue.loaded) _withdrawNotice(_catalogue.takeFailure());
    _catalogue.selectFromCatalogue(
      snapshot,
      savedLocation: savedLocation,
      keepSelection: keepSelection,
      tunnelActive: isTunnelActive,
      tiedLocation: _amneziaTiedLocation,
    );
    _prepareProfilesInBackground();
  }

  /// The server [id] when an AmneziaWG profile ties this device to it, listed
  /// or not: connecting to another one would release that profile and move the
  /// device, for a server nobody chose. Kept, it is shown as unavailable
  /// ([selectedLocationUnlisted]).
  Location? _amneziaTiedLocation(String? id) =>
      !hasAmneziaProfile || activeDeviceLocation?.id != id
      ? null
      : selectedLocation?.id == id
      ? selectedLocation
      : activeDeviceLocation;

  /// A catalogue published before the list of devices could not know that
  /// tie: another location, which nobody chose, took the place of the chosen
  /// one, given back here. A connection under way goes where it was asked to;
  /// its end comes back here.
  void _selectTiedLocation() {
    final Location? tied = _amneziaTiedLocation(_catalogue.preferredId);
    if (tied == null || selectedLocation == null || isConnecting) return;
    selectedLocation = locations.firstWhere(
      (Location location) => location.id == tied.id,
      orElse: () => tied,
    );
  }

  /// Starts the startup catalogue request. The returned call publishes it
  /// once the stored account is restored, on every path, with the startup
  /// rule (the saved location, else the first) and the state seen before
  /// that restoration, which may publish a migration or end the session.
  Future<void> Function() _startStartupCatalogue(String? savedLocation) {
    final snapshot = _catalogue.snapshot;
    final bool keepSelection = isConnecting || isLocationMigrationLocked;
    final ending = _ending;
    ListRead? publication;
    final Future<List<Location>> request = Future<List<Location>>.sync(
      () => _readLocations(
        check: () {
          if (_disposed) throw const SessionOperationCancelled();
          publication?.check();
        },
      ),
    );
    // Observed at once: an early return never leaves an uncaught failure.
    unawaited(request.then<void>((_) {}, onError: (Object _, StackTrace _) {}));
    // The restoration does not start a second request meanwhile.
    isLoadingLocations = true;
    return () async {
      if (_disposed) return;
      // Taken after the restoration: a session end or a new guest scope
      // meanwhile does not drop this public catalogue.
      final read = publication = _catalogue.begin();
      final operation = _sessionOperation;
      try {
        final List<Location> received = await request;
        if (!_fillsCatalogue(read, operation)) return;
        _publishLocations(
          received,
          snapshot,
          savedLocation: savedLocation,
          keepSelection: keepSelection,
        );
        if (!read.current) notifyListeners();
      } on _CatalogueDeferred catch (held) {
        if (read.current && notice == null && identical(ending, _ending)) {
          _catalogue.failed(notice = held.notice);
        }
      } on ApiFailure catch (error) {
        // The restoration's notice, or the end that cleared it, wins as it
        // did when this failure was reported first.
        if (read.current && notice == null && identical(ending, _ending)) {
          _setApiFailureNotice(error);
          _catalogue.failed(notice);
        }
      } catch (_) {
        // Like a failure: a later restoration, resume or refresh loads it.
      } finally {
        if (read.finish()) {
          // A session ended or replaced meanwhile leaves no later notify: a
          // home admitted while this request was pending repaints here.
          notifyListeners();
        }
      }
      if (isSignedIn) _reloadCatalogueIfMissing();
    };
  }

  /// Loads again, in the background, a catalogue that failed or came back
  /// empty. A failure of any kind is never shown: the next restoration,
  /// resume or stopped tunnel tries again (OFFLINE-RESTORE-CATALOGUE-01).
  /// It never counts as a stage of the connection or disconnection traced
  /// around its caller.
  ///
  /// [resumed]: also when the chosen location had lost its protocol in the
  /// list kept, which may offer it again. The choice stays, listed or not.
  void _reloadCatalogueIfMissing({bool resumed = false}) {
    final withoutProtocol =
        resumed &&
        _catalogue.loaded &&
        selectedLocation?.supports(_connectionPreference.engine) == false;
    if (_disposed ||
        (_catalogue.loaded && !withoutProtocol) ||
        isLoadingLocations ||
        _catalogueDeferral != null ||
        !_sessionOperation.isCurrent) {
      return;
    }
    final Future<void> reload = ConnectionTiming.unobserved(
      () => refreshLocations(quiet: true, keepSelection: withoutProtocol),
    );
    unawaited(reload.then<void>((_) {}, onError: (Object _, StackTrace _) {}));
  }

  /// [onCredentialsAccepted] runs once the server has accepted these
  /// credentials, before the session they open may replace the screen (a
  /// guest's separate login ends the guest session first, which removes the
  /// form before this returns): the form offers them to the password manager
  /// there, and never when it goes away otherwise.
  Future<bool> signIn({
    required String email,
    required String password,
    VoidCallback? onCredentialsAccepted,
  }) async {
    if (_disposed) return false;
    if (_session != null &&
        (profile?.isGuest == true || profile?.profileRedacted == true)) {
      return _signInSeparately(
        email: email,
        password: password,
        onCredentialsAccepted: onCredentialsAccepted,
      );
    }
    return _authenticate(
      () => _api.login(email: email, password: password),
      verificationNeeded: false,
      onCredentialsAccepted: onCredentialsAccepted,
    );
  }

  /// [onCredentialsAccepted]: as for [signIn], once the account is created.
  Future<bool> register(
    RegisterAccountRequest request, {
    VoidCallback? onCredentialsAccepted,
  }) => _authenticate(
    () => _api.register(request),
    verificationNeeded: true,
    onCredentialsAccepted: onCredentialsAccepted,
  );

  Future<bool> _authenticate(
    Future<AuthSession> Function() request, {
    required bool verificationNeeded,
    required VoidCallback? onCredentialsAccepted,
  }) async {
    if (_disposed ||
        sessionTermination != null ||
        _session != null ||
        isAuthenticating ||
        isGuestActionBusy) {
      return false;
    }
    _sessionOperation.invalidate();
    _invalidateListRefreshes();
    _openSessionScope();
    _resetMigration();
    final SessionOperation operation = _sessionOperation;
    if (!operation.isCurrent) return false;
    final authenticationOwner = _beginAuthentication();
    AuthSession? received;
    try {
      notice = null;
      notifyListeners();
      try {
        final session = await _resendPassingRefusal(
          request,
          check: operation.check,
        );
        received = session;
        operation.check();
        onCredentialsAccepted?.call();
        final bool restored = await _setSession(
          session,
          verificationNeeded: verificationNeeded,
        );
        operation.check();
        if (restored &&
            verificationNeeded &&
            session is RegistrationResult &&
            !session.verificationEmailSent) {
          notice = _controllerNotice('account_created_email_unavailable');
        }
        return restored;
      } on ApiFailure catch (error) {
        operation.check();
        _setApiFailureNotice(error, longLimit: true);
        return false;
      } on NativeVpnException catch (error) {
        operation.check();
        await _handleInitialSessionWriteFailure(error);
        return false;
      } finally {
        if (_ownsAuthentication(authenticationOwner)) {
          _finishAuthentication(authenticationOwner);
          notifyListeners();
        }
      }
    } on SessionOperationCancelled {
      return false;
    } finally {
      _logoutUnlessAdopted(received);
    }
  }

  Future<bool> requestPasswordReset(String email) async {
    if (_disposed ||
        sessionTermination != null ||
        isAuthenticating ||
        isGuestActionBusy) {
      return false;
    }
    final operation = _sessionOperation;
    final owner = _beginAuthentication();
    bool isCurrent() =>
        _ownsAuthentication(owner) && identical(operation, _sessionOperation);
    notice = null;
    notifyListeners();
    try {
      await _resendPassingRefusal(
        () => _api.requestPasswordReset(email),
        check: () {
          if (!isCurrent()) throw const SessionOperationCancelled();
        },
      );
      if (!isCurrent()) return false;
      notice = _controllerNotice('password_reset_sent');
      return true;
    } on ApiFailure catch (error) {
      if (!isCurrent()) return false;
      _setApiFailureNotice(error, longLimit: true);
      // The sheet takes this notice away as it closes the request.
      await _restartAdvice;
      return false;
    } on SessionOperationCancelled {
      return false;
    } finally {
      if (_ownsAuthentication(owner)) {
        _finishAuthentication(owner);
        notifyListeners();
      }
    }
  }

  // The session scope a resend is in flight for.
  SessionOperation? _verificationResend;
  bool get isResendingVerification =>
      _sessionOperation.isCurrent &&
      identical(_verificationResend, _sessionOperation);

  /// One request at a time in a session: the answer of an earlier one never
  /// replaces the result of the latest.
  Future<void> resendVerification() async {
    final SessionOperation owner = _sessionOperation;
    if (_disposed || token == null || isResendingVerification) return;
    _verificationResend = owner;
    notifyListeners();
    try {
      await _resendVerification();
    } finally {
      if (identical(_verificationResend, owner)) {
        _verificationResend = null;
        notifyListeners();
      }
    }
  }

  Future<void> _resendVerification() async {
    if (_accessDueForRenewal && !await _renewAccessForOperation()) return;
    final SessionOperation operation = _sessionOperation;
    if (!operation.isCurrent) return;
    try {
      if (token == null) return;
      notice = null;
      notifyListeners();
      try {
        await _resendPassingRefusal(
          () => _authorized(_api.resendVerification, check: operation.check),
          check: operation.check,
        );
        operation.check();
        notice = _controllerNotice('verification_email_sent');
      } on ApiFailure catch (error) {
        operation.check();
        await _handleSessionFailure(error, operation);
        operation.check();
        _setApiFailureNotice(error, longLimit: true);
      }
      notifyListeners();
    } on SessionOperationCancelled {
      return;
    }
  }

  // A device list belongs to the account, even across token rotations.
  // Never apply its delay to a different account or to another resource.
  ({
    Object lineage,
    _ApiWait until,
    Object reader,
    _RequestBudget budget,
  })? _deviceDelay;

  _DeviceReadDeferred? get _deviceDeferral {
    final held = _deviceDelay;
    if (held == null || !_currentLineage(held.lineage)) return null;
    final left = held.until.left(_monotonicNow());
    return left > Duration.zero ? _DeviceReadDeferred(left) : null;
  }

  /// All GETs of the same list share a budget, including the second send
  /// inside [_authorized] when a 401 has just renewed the access.
  Future<DeviceList> _readDeviceList({
    required void Function() check,
    void Function()? checkAuthorization,
    _RequestBudget? budget,
    bool afterStop = false,
    Future<DeviceList> Function(String token)? send,
  }) {
    final requests = budget ?? _RequestBudget();
    // A replacement can share the budget of a still unanswered GET.
    // Only the reader that actually waited can release its own delay.
    final reader = Object();
    final lineage = _sessionOperation.lineage;
    const exhausted = ApiException(
      statusCode: null,
      errorCode: 'account_changed_concurrently',
    );
    if (requests.exhausted) return Future.error(exhausted);

    Future<DeviceList> attempt() {
      var first = true;
      return _authorized((access) async {
        if (!first) {
          // A renewed token remains valid even when this particular read
          // has spent its last send. Do not report the old token's 401.
          if (requests.exhausted) throw exhausted;
          requests.sent++;
        }
        first = false;
        // The retry of this very request has already waited its delay.
        final held = _deviceDeferral;
        if (held != null && !identical(_deviceDelay?.reader, reader)) {
          throw held;
        }
        if (identical(_deviceDelay?.reader, reader)) _deviceDelay = null;
        try {
          return await (send ?? _api.listDevices)(access);
        } on ApiException catch (error) {
          final seconds = error.retryAfterSeconds ?? 0;
          if (_currentLineage(lineage) &&
              seconds > 0 &&
              (error.statusCode == 429 ||
                  error.statusCode == 503 ||
                  error.code == 'account_changed_concurrently')) {
            final asked = Duration(seconds: seconds);
            if (asked > (_deviceDeferral?.left ?? Duration.zero)) {
              _deviceDelay = (
                lineage: lineage,
                until: _ApiWait(_monotonicNow(), asked),
                reader: reader,
                budget: requests,
              );
            }
          }
          rethrow;
        }
      }, check: checkAuthorization ?? check);
    }

    return afterStop
        ? _resendAfterTunnelStop(
            attempt,
            check: check,
            directRead: true,
            budget: requests,
          )
        : _resendPassingRefusal(
            attempt,
            check: check,
            harmless: true,
            budget: requests,
          );
  }

  Future<void> refreshDevices() => _refreshDevices();

  /// [quiet]: a read the user did not ask for, whose failure is not shown.
  Future<void> _refreshDevices({
    bool quiet = false,
    bool again = false,
    bool onResume = false,
    Future<DeviceList> Function(ListRead read)? resume,
  }) async {
    // A manual refresh cannot supersede the retry already waiting.
    if (resume == null && isLoadingDevices && _deviceDeferral != null) return;
    // A restoration continues the authorized read it already started.
    if (resume == null &&
        _accessDueForRenewal &&
        !await _renewAccessForOperation()) {
      return;
    }
    final SessionOperation operation = _sessionOperation;
    if (_disposed || !operation.isCurrent) return;
    // A renewal may have waited for a concurrent read or session change.
    if (onResume &&
        (_inventory.known || isLoadingDevices || _deviceDeferral != null)) {
      return;
    }
    try {
      if (token == null) return;
      final read = _devices.begin(operation);
      notifyListeners();
      final doubt = _inventory.settleableDoubt;
      try {
        // Two manual reads can share one access renewal. Both may finish
        // their authorized GET, but only the latest can publish or retry.
        final DeviceList received = await (resume?.call(read) ??
            _readDeviceList(
              check: read.check,
              checkAuthorization: operation.check,
            ));
        operation.check();
        if (!read.current) return;
        final previous = currentDevice;
        _publishDevices(received, doubt);
        _withdrawNotice(_devices.takeFailure());
        _tellDeviceRemoved();
        if (previous != null &&
            (previous.location?.id != currentDevice?.location?.id ||
                (_activeWireGuard(previous) &&
                    !_activeWireGuard(currentDevice)) ||
                (_hasAmnezia(previous) && !hasAmneziaProfile))) {
          _cancelProfilePreparation();
        }
        _prepareProfilesInBackground();
      } on ApiFailure catch (error) {
        operation.check();
        // A 401 still invalidates this exact active session even when another
        // list request superseded its UI result. A replaced session is guarded
        // by operation.check() before interpreting the response.
        await _handleSessionFailure(error, operation);
        operation.check();
        if (!read.current) return;
        deviceListMayBeOutdated = true;
        if (quiet) {
          _schedulePreparationRetry(error, listMissedAgain: again);
          return;
        }
        _setApiFailureNotice(error);
        _devices.failed(notice);
      } finally {
        if (read.finish()) notifyListeners();
      }
    } on SessionOperationCancelled {
      return;
    }
  }

  Future<void> selectLocation(Location location) async {
    _cancelLocationChange();
    await _selectLocation(location);
  }

  Future<void> _selectLocation(Location location) async {
    if (isLocationMigrationLocked) {
      notice = _controllerNotice(
        'location_migration_pending',
        arguments: <String, Object?>{'target': _migrationTargetLabel()},
      );
      notifyListeners();
      return;
    }
    if (location.id != selectedLocation?.id) _leavePreparedLocation();
    _catalogue.choose(location);
    // Another location is another occasion to ask for stealth entries.
    _stealth?.unavailableDevices.clear();
    _prepareProfilesInBackground();
    await _persistUiPreference(
      'location',
      () => _preferences.writeSelectedLocation(location.id),
    );
  }

  Future<void> resumeLocationMigration() async {
    if (_accessDueForRenewal && !await _renewAccessForOperation()) return;
    if (!_sessionOperation.isCurrent ||
        isStartingLocationMigration ||
        isConnecting ||
        isChangingLocation ||
        isIdentityBusy ||
        locationMigration == null) {
      return;
    }
    final _MigrationContext context = _migrationScope();
    await _followLocationMigration(context, refreshFirst: true);
  }

  /// Shortcut for the choice that names [protocol] itself.
  Future<void> selectProtocol(VpnProtocol protocol) =>
      selectProtocolPreference(ProtocolPreference.ofEngine(protocol));

  /// The protocol shown is not the saved one, which could not be written, or
  /// read: choosing it again saves it.
  bool get isProtocolPreferenceUnsaved => _uiPreferenceUnsaved('protocol');

  /// The same for the location.
  bool get isLocationPreferenceUnsaved => _uiPreferenceUnsaved('location');

  Future<void> selectProtocolPreference(ProtocolPreference preference) async {
    if (!canSelectProtocol) return;
    await _selectProtocolPreference(preference);
  }

  Future<void> _selectProtocolPreference(ProtocolPreference preference) async {
    protocolPreference = preference;
    // The refusal that asked for this choice is over.
    if (connectionFailure?.arguments['code'] ==
        'protocol_unavailable_at_location') {
      notice = null;
    }
    await _persistUiPreference(
      'protocol',
      () => _preferences.writeSelectedProtocol(preference.storageValue),
    );
  }

  Future<void> setThemeMode(ThemeMode mode) async {
    themeMode = mode;
    await _persistUiPreference(
      'theme',
      () => _preferences.writeThemeMode(mode.name),
    );
  }

  Future<void> connect() => _connectWithGuestRetry();

  Future<void> disconnect({
    bool cancelPendingConnection = true,
    bool userRequested = false,
    bool forceNativeStop = false,
  }) => _disconnect(
    cancelPendingConnection: cancelPendingConnection,
    userRequested: userRequested,
    forceNativeStop: forceNativeStop,
  );

  // A state event can prove the tunnel ended before the command confirms
  // its bookkeeping. Only a completed command may prompt for a review.
  Future<bool> _disconnect({
    bool cancelPendingConnection = true,
    bool userRequested = false,
    bool forceNativeStop = false,
  }) => ConnectionTiming.run('disconnect', () async {
    if (cancelPendingConnection) _cancelLocationChange();
    _work.beginStop(cancelPending: cancelPendingConnection);
    try {
      if (cancelPendingConnection) {
        _releaseConnectionWork();
        notifyListeners();
      }
      final SessionOperation operation = _sessionOperation;
      if (!operation.isCurrent) return false;
      void check() {
        if (!_sameSession(operation)) throw const SessionOperationCancelled();
      }

      try {
        if (tunnelState.phase == VpnRuntimePhase.idle && !forceNativeStop) {
          return false;
        }
        final VpnRuntimeState before = tunnelState;
        final int revision = _work.revision;
        final VpnProtocol? stoppingProtocol = before.protocol;
        _locationChangeOperation?.tunnelInPlace = false;
        notice = null;
        tunnelState = VpnRuntimeState(
          phase: VpnRuntimePhase.disconnecting,
          protocol: tunnelState.protocol,
        );
        notifyListeners();
        var confirmed = false;
        try {
          final systemGateway = userRequested ? _systemGateway : null;
          if (systemGateway == null) {
            await _tunnel.disconnect().timeout(const Duration(seconds: 15));
          } else {
            await systemGateway.disconnectByUser().timeout(
              const Duration(seconds: 15),
            );
          }
          _monitor.noteStop();
          _renewConnections();
          check();
          if (systemGateway == null) {
            tunnelState = const VpnRuntimeState(phase: VpnRuntimePhase.idle);
          } else {
            // The stop may already have emitted its own state. Only events
            // received during this read supersede a successful snapshot.
            final readingAt = _work.revision;
            VpnRuntimeState snapshot;
            try {
              snapshot = await _tunnel.getState().timeout(
                const Duration(seconds: 5),
              );
            } catch (_) {
              // The stop was answered: a read refused after it says nothing
              // against it. Native code publishes the end of every stop before
              // that answer; without one it stopped nothing (it opened
              // Android's settings) and the state shown before still holds.
              snapshot = revision == _work.revision ? before : tunnelState;
            }
            check();
            if (readingAt == _work.revision) tunnelState = snapshot;
          }
          confirmed = true;
        } on TimeoutException {
          check();
          // Android can publish the final state before it finishes clearing
          // the resume record. A late reply cannot undo that publication.
          // An internal stop still has to fail the move on a missing reply.
          final ended =
              revision != _work.revision && _leavesNoTunnel(tunnelState);
          if (ended && cancelPendingConnection) return false;
          tunnelState = VpnRuntimeState(
            phase: VpnRuntimePhase.error,
            protocol: stoppingProtocol,
            messageCode: ended ? 'tunnel_stop_failed' : 'tunnel_stop_timeout',
            noTunnelLeft: ended,
            hostWithoutTunnel: _keepsHostWithoutTunnel(tunnelState),
          );
          _connectionNotice = notice = ended
              ? _controllerNotice(
                  'tunnel_stop_failed',
                  diagnosticCode: 'VPN-STOP · tunnel_stop_failed',
                )
              : _controllerNotice(
                  'flutter_disconnect_timeout',
                  diagnosticCode: 'VPN-STOP · flutter_disconnect_timeout',
                );
        } on NativeVpnException catch (error) {
          check();
          // A stop refused before it began (a newer command, a failed resume
          // write before a change of tunnel) leaves the tunnel running: only
          // a reported stop ends it. The user's own stop ends it even when its
          // record could not be written: native code published that error once
          // the tunnel was gone, with the host and the lockdown it knows.
          final VpnRuntimeState shown = tunnelState;
          if (shown.phase != VpnRuntimePhase.error ||
              shown.messageCode != error.code ||
              !shown.noTunnelLeft) {
            tunnelState = VpnRuntimeState(
              phase: VpnRuntimePhase.error,
              protocol: stoppingProtocol,
              messageCode: error.code,
              noTunnelLeft: _leavesNoTunnel(shown),
            );
          }
          _connectionNotice = notice = _nativeNotice(
            error.code,
            protocol: stoppingProtocol,
          );
        } catch (_) {
          check();
          tunnelState = VpnRuntimeState(
            phase: VpnRuntimePhase.error,
            protocol: stoppingProtocol,
            messageCode: 'flutter_disconnect_unexpected',
            noTunnelLeft: _leavesNoTunnel(tunnelState),
            hostWithoutTunnel: _keepsHostWithoutTunnel(tunnelState),
          );
          _connectionNotice = notice = _controllerNotice(
            'flutter_disconnect_unexpected',
            diagnosticCode: 'APP-STOP · flutter_disconnect_unexpected',
          );
        }
        _syncTunnelMetricsTimer();
        if (!isTunnelActive && isSignedIn) _reloadCatalogueIfMissing();
        notifyListeners();
        return confirmed;
      } on SessionOperationCancelled {
        return false;
      }
    } finally {
      _work.endStop();
      notifyListeners();
      // A follow a tunnel held waits for this stop to end: native code's
      // state may reach this controller before or after this answer.
      _followMigrationHeldByTunnel();
    }
  });

  /// Cancels local preparation and asks native code to confirm a stop even
  /// before Flutter has observed a tunnel state. Accepted remote migrations
  /// remain tracked, but can never continue this cancelled tunnel attempt.
  Future<void> cancelConnectionAttempt() async {
    if (canCancelConnectionAttempt) {
      await disconnect(forceNativeStop: true);
      return;
    }
    // The attempt completed while the last frame still showed Cancel: the
    // tap must not be dropped with the tunnel left up, so it stops it.
    if (!_disposed &&
        _sessionOperation.isCurrent &&
        !isDisconnecting &&
        isConnected) {
      await requestUserDisconnect();
    }
  }

  ({SessionOperation scope, Future<void> done})? _userDisconnect;

  /// The visible Disconnect control respects Android's system-owned
  /// always-on/lockdown setting. Internal disconnects (server changes,
  /// cleanup, logout) intentionally continue to call [disconnect] directly.
  Future<void> requestUserDisconnect() {
    // A stop already under way: its button is disabled from the next frame
    // on, and a tap on the frame still on screen adds nothing to it. Once a
    // stop began, native code no longer holds the VPN established and
    // publishes its permanent VPN as unknown (Android 12+): read here, that
    // second tap opened Android's settings while the first stop was ending.
    if (isDisconnecting || tunnelState.phase == VpnRuntimePhase.disconnecting) {
      // An internal stop may still belong to a move that would reconnect.
      _cancelLocationChange();
      return Future<void>.value();
    }
    // After a completed end (sign-out, expiry), nothing reopens the scope
    // before an admission or a return to the app: without an account, this
    // stop opens it, or the welcome page's « Se déconnecter » (a VPN host
    // without a tunnel) would do nothing. A session, or an end still under
    // way, keeps its own scope.
    _ensureAnonymousGuestScope();
    // Reserve the stop before Android answers. A guest token rotation keeps
    // this request, but a new session must be able to stop its own tunnel.
    final pending = _userDisconnect;
    if (pending != null && _sameSession(pending.scope)) return pending.done;
    final operation = _sessionOperation;
    final done = Completer<void>();
    _userDisconnect = (scope: operation, done: done.future);
    done.complete(
      _stopByUser(operation).whenComplete(() {
        if (identical(_userDisconnect?.done, done.future)) {
          _userDisconnect = null;
        }
      }),
    );
    return done.future;
  }

  Future<void> _stopByUser(SessionOperation operation) async {
    // Read before the cancellation below releases this controller's own
    // connection work (see idleShown).
    final bool ownAttempt = canCancelConnectionAttempt;
    // Revoke automatic restart before even waiting for Android's settings read.
    _cancelLocationChange();
    final VpnRuntimePhase phase = tunnelState.phase;
    // Only the stop of a connected tunnel may lead to a review request.
    final bool wasConnected = phase == VpnRuntimePhase.connected;
    final bool idleShown = phase == VpnRuntimePhase.idle && !ownAttempt;
    final bool confirmed;
    // Decided here: a connected tunnel, whose permanent VPN is Android's own
    // answer, and this controller's attempt before native code shows it. Native
    // code decides any other stop (docs/ARCHITECTURE.md, `disconnectByUser`).
    final bool appDecides =
        wasConnected || (phase == VpnRuntimePhase.idle && ownAttempt);
    if (supportsSystemProtectionSettings) {
      await refreshSystemProtection(notify: false);
      if (!_sameSession(operation)) return;
      final SystemVpnProtection protection = systemProtection;
      if (appDecides && protection.alwaysOn != false) {
        final cancelReview = _reviews?.expectSettingsStop(wasConnected);
        if (await openSystemVpnSettings()) return;
        // No visit took place: Android's VPN settings cannot open on this
        // device (some Android TV builds have none). The tap did nothing and
        // left the tunnel up (VM campaign of 11/12/2026): the stop is made in
        // the app instead, as without a permanent VPN, and no review waits
        // for a return from those settings. Native code, whose own attempt
        // fails the same way, stops the tunnel in the app too.
        cancelReview?.call();
        if (!_sameSession(operation)) return;
      }
      // A stop from outside this button may have begun during either read.
      if (isDisconnecting ||
          tunnelState.phase == VpnRuntimePhase.disconnecting) {
        return;
      }
      confirmed = await _disconnect(
        userRequested: true,
        forceNativeStop: idleShown,
      );
    } else {
      confirmed = await _disconnect();
    }
    if (confirmed && wasConnected && _sameSession(operation)) {
      _reviews?._afterUserStop(tunnelState);
    }
  }

  /// Opens Android's VPN settings. False when they could not open, nothing
  /// shown (a device without them, as some Android TV builds are).
  Future<bool> openSystemVpnSettings() async {
    final gateway = _systemGateway;
    if (gateway == null) return false;
    try {
      await gateway.openVpnSettings();
      return true;
    } catch (_) {
      // Android Settings is an optional handoff. Its availability must not
      // alter the live tunnel state or show a misleading protection status.
      // The hint that sends a stop there is no longer shown in this run.
      if (!_disposed && !_vpnSettingsUnavailable) {
        _vpnSettingsUnavailable = true;
        notifyListeners();
      }
      return false;
    }
  }

  /// Called when this app returns from Android Settings. This performs only a
  /// local platform read; it never connects or calls the control-plane API.
  Future<void> refreshSystemProtection({bool notify = true}) async {
    final gateway = _systemGateway;
    if (gateway == null) return;
    try {
      final SystemVpnProtection protection = await gateway
          .getSystemVpnProtection();
      if (_disposed) return;
      tunnelState = tunnelState.copyWith(systemProtection: protection);
      if (notify) notifyListeners();
    } catch (_) {
      if (_disposed) return;
      tunnelState = tunnelState.copyWith(
        systemProtection: const SystemVpnProtection(),
      );
      if (notify) notifyListeners();
    }
  }

  /// [hidden]: the app is no longer on screen. An inactive app (split
  /// screen, the notification shade over it) is still visible.
  void onAppPaused({bool hidden = true}) {
    _monitor.pause(hidden: hidden);
    _syncTunnelMetricsTimer();
    _billing.onAppPaused();
  }

  Future<void> onAppResumed() async {
    if (_disposed) return;
    final currentResume = _monitor.resume();
    // The device may have changed network while the app was away.
    _renewConnections();
    _syncTunnelMetricsTimer();
    final resumedOperation = _sessionOperation;
    final authenticationGeneration = _authenticationGeneration;
    final mayResumeGuest = !isAuthenticating;
    await _reconcileTunnelState();
    if (_disposed) return;
    _reviews?._afterReturnFromVpnSettings(tunnelState);
    if (_unreadUiPreferences.isNotEmpty) {
      await _rereadUiPreferences();
      if (_disposed) return;
      _noticeUnreadChoices();
    }
    if (_guestAccount.unreadHome != null) {
      await _rereadGuestHome();
      if (_disposed) return;
    }
    // Authentication may have started and finished while the snapshot waited.
    // That earlier resume must not revive a credential for another account.
    if (mayResumeGuest &&
        !isAuthenticating &&
        !_restoration.pending &&
        authenticationGeneration == _authenticationGeneration &&
        identical(resumedOperation, _sessionOperation)) {
      if (profile?.isGuest == true || profile?.profileRedacted == true) {
        if (_session?.expiresAt.isAfter(DateTime.now()) == false &&
            !identical(_session, _clockAheadSession)) {
          if (await _renewGuestSession() == _GuestRecovery.denied) {
            await _settleDeniedGuest(asked: false);
          }
        } else {
          await refreshGuestAccount();
          _renewGuestAhead();
        }
      } else if (isSignedIn && _personalSession) {
        if (_renewalStore != null) await _refreshPersonalSessionOnResume();
        // The user may be back from confirming the address: that changes the
        // profile, and the access to the VPN, without any change of
        // subscription to announce it.
        if (!_disposed && _profileAwaited) {
          await refreshGuestAccount();
        } else if (mayNeedEmailVerification) {
          unawaited(refreshGuestAccount());
        }
      } else if (_guestRecoveryDeferredHere &&
          profile == null &&
          !isInitializing &&
          !isGuestActionBusy) {
        await _retryGuestRecovery(asked: false);
        notifyListeners();
      } else if (_session == null && !isInitializing && !isGuestActionBusy) {
        await _resumeGuestSession(_sessionOperation);
      }
    }
    // Started before the slower work below, which cannot hold or skip it.
    if (isSignedIn) _reloadCatalogueIfMissing(resumed: true);
    _refreshStealthInBackground();
    if (tunnelState.isReconnecting) _doubtDevices();
    if (_preparedGateway != null && isSignedIn && !_inventory.known) {
      // Admission can leave a retry waiting or the last GET in flight.
      // Returning to the foreground joins it without retiring its answer.
      if (!isLoadingDevices && _deviceDeferral == null) {
        unawaited(_refreshDevices(onResume: true));
      }
    } else {
      _prepareProfilesInBackground();
    }
    // A newer pause or resume owns Play while the tunnel/profile reads wait.
    if (!_disposed && currentResume()) {
      unawaited(_billing.onAppResumed());
    }
    await refreshSystemProtection();
    _syncDiagnosticSession();
    await _diagnostics?.retryPending();
  }

  Future<void> _reconcileTunnelState() async {
    if (isInitializing || sessionTermination != null) return;
    final operation = _sessionOperation;
    final requestedFor = tunnelState;
    final stillCurrent = _work.beginResumeRead();
    try {
      final state = await _tunnel.getState().timeout(
        const Duration(seconds: 5),
      );
      if (!_disposed &&
          identical(operation, _sessionOperation) &&
          identical(requestedFor, tunnelState) &&
          stillCurrent() &&
          sessionTermination == null) {
        _onTunnelState(state);
      }
    } catch (_) {
      // A resume snapshot is informative; retain newer events and proven state.
    }
  }

  /// Nothing under way needs the identity of a device, or changes it.
  bool get canRevokeDevice => !isIdentityBusy && !isChangingLocation;

  Future<bool> revokeDevice(VpnDevice device) async {
    if (isSignedIn && !canRevokeDevice) {
      // Something began while the user was asked to confirm.
      notice = const AppNotice(
        titleKey: 'notice.controller.title',
        messageKey: 'notice.retryLater',
        arguments: <String, Object?>{'code': 'revoke_unexpected'},
      );
      notifyListeners();
      return false;
    }
    return _revokeDeviceById(device.deviceId);
  }

  /// A 401 renews a guest token once: the revocation then runs again with the
  /// new token, as a connection does (A13-dart-vpn-02).
  Future<bool> _revokeDeviceById(
    String deviceId, {
    bool afterGuestRenewal = false,
    bool amneziaOnly = false,
  }) async {
    final lineage = _sessionOperation.lineage;
    final epoch = _deviceEpoch;
    final lastProfile = amneziaOnly && amneziaOnlyProfile;
    final keepDevice = amneziaOnly && !lastProfile;
    bool sameTarget() =>
        identical(lineage, _sessionOperation.lineage) &&
        epoch == _deviceEpoch &&
        (!amneziaOnly || lastProfile == amneziaOnlyProfile);

    if ((_guestRenewal != null || _accessDueForRenewal) &&
        !await _renewedForIdentityWork(IdentityMutation(revokesDevice: true))) {
      return false;
    }
    final SessionOperation operation = _sessionOperation;
    if (!operation.isCurrent ||
        !sameTarget() ||
        (amneziaOnly &&
            (!canRevokeAmneziaProfile || currentDeviceId != deviceId))) {
      return false;
    }
    var guestRenewed = false;
    try {
      final UserProfile? activeProfile = profile;
      if (!isSignedIn ||
          activeProfile == null ||
          token == null ||
          !canRevokeDevice) {
        return false;
      }
      final owner = _work.beginIdentity(revokesDevice: true);
      notice = null;
      notifyListeners();
      try {
        final target = deviceId == currentDeviceId
            ? _identityScope(deviceId)
            : null;
        if (target != null) {
          _cancelProfilePreparation();
          final guarded = amneziaOnly || hasAmneziaProfile;
          await disconnect();
          operation.check();
          target.check();
          if (guarded && tunnelState.phase != VpnRuntimePhase.idle) {
            return false;
          }
        }
        void check() {
          operation.check();
          target?.check();
          // The confirmation distinguished removing one profile from releasing the last slot.
          if (amneziaOnly &&
              (!hasAmneziaProfile ||
                  lastProfile != amneziaOnlyProfile ||
                  tunnelState.phase != VpnRuntimePhase.idle)) {
            throw const SessionOperationCancelled();
          }
        }

        if (amneziaOnly) {
          if (target == null) return false;
          _checkAmneziaRetry(currentDevice?.location?.id);
          final devices = await _refreshDevicesForConnection(
            identityContext: target,
          );
          check();
          if (!_hasAmnezia(_deviceFromSnapshot(devices, deviceId))) {
            return false;
          }
        }
        Future<void> revoke(String access) => amneziaOnly
            ? (_api as AmneziaApiRepository).revokeAmneziaProfile(
                token: access,
                deviceId: deviceId,
              )
            : _api.revokeDevice(token: access, deviceId: deviceId);

        // The tunnel of this device has just stopped for this request.
        var sent = 0;
        await _resendAfterTunnelStop(() async {
          sent++;
          try {
            await _authorized(
              (access) => target != null && _tunnel is AmneziaNativeGateway
                  ? _sendAmneziaRevocation(
                      activeProfile.userId,
                      deviceId,
                      () => revoke(access),
                    )
                  : _inventory.sendChange(() => revoke(access)),
              check: check,
            );
          } on ApiFailure catch (error) {
            // Unknown once sent again: the first request reached the API, and
            // only its answer was lost.
            if (sent == 1 || error.statusCode != 404) rethrow;
          }
        }, check: check);
        operation.check();
        target?.check();
        if (keepDevice) {
          _leaveAmneziaRemoved(lineage);
          await _stored(
            () => (_tunnel as AmneziaNativeGateway).clearAmneziaIdentity(
              accountId: activeProfile.userId,
              deviceId: deviceId,
            ),
            check: target!.check,
          );
          _amneziaRevocation = null;
          target.check();
          _removeAmneziaMetadata(deviceId);
        } else {
          _removeFromDevices(deviceId);
          notifyListeners();
          if (target != null) {
            _inventory.removedByUser(lineage);
            await _clearLocalIdentity(
              operation,
              target,
              activeProfile.userId,
              deviceId,
            );
            operation.check();
            target.check();
            currentDeviceId = null;
            if (_claimedElsewhere) _inventory.requireAccount(_deviceEpoch);
            _resetMigration();
          }
        }
        if (target != null) _amneziaRenewalLineage = null;
        await refreshDevices();
        operation.check();
        notice = amneziaOnly
            ? _amneziaNotice(
                'connection.amneziaRemoved',
                kind: AppNoticeKind.success,
              )
            : _controllerNotice('device_revoked');
        return true;
      } on SessionOperationCancelled {
        return false;
      } on ApiFailure catch (error) {
        operation.check();
        // The API may have removed it all the same.
        if (keepDevice && !DeviceInventory.refused(error)) {
          _leaveAmneziaRemoved(lineage);
        }
        guestRenewed = await _handleSessionFailure(
          error,
          operation,
          owner: owner,
          allowGuestRenewal: !afterGuestRenewal,
        );
        operation.check();
        _setApiFailureNotice(error);
        if (amneziaOnly) {
          _explainAmneziaFailure(
            error,
            amnezia: true,
            at: currentDevice?.location?.id,
          );
        }
        return false;
      } catch (_) {
        operation.check();
        notice = _controllerNotice(
          'revoke_unexpected',
          diagnosticCode: 'APP-DEVICE · revoke_unexpected',
        );
        return false;
      } finally {
        // Whatever retires this operation (a session end, a guest renewal)
        // releases the revocation with it.
        _work.releaseIdentity(owner);
        if (operation.isCurrent) {
          notifyListeners();
          // The answer was lost: the list tells whether the device is gone.
          if (_inventory.inDoubt) _prepareProfilesInBackground();
        }
      }
    } on SessionOperationCancelled {
      // The renewal retired this operation: revoke once more with its token.
      if (!guestRenewed) return false;
    }
    if (!sameTarget()) return false;
    return _revokeDeviceById(
      deviceId,
      afterGuestRenewal: true,
      amneziaOnly: amneziaOnly,
    );
  }

  // The key must be gone before its device binding, and the migration last.
  // Keep the two store writes separate so each retry rechecks its owner.
  Future<void> _clearLocalIdentity(
    SessionOperation operation,
    _IdentityOperation target,
    String accountId,
    String? deviceId, {
    IpActivationAttempt? networkAttempt,
    _MigrationContext? migrationContext,
  }) async {
    void check() {
      target.check();
      networkAttempt?.check();
      migrationContext?.check();
    }

    await _stored(
      () => _tunnel.clearAccountIdentity(
        accountId: accountId,
        expectedDeviceId: deviceId,
      ),
      check: check,
    );
    operation.check();
    check();
    await _sessionWrite(
      operation,
      () => _sessionStore.clearCurrentDeviceId(userId: accountId),
      migrationContext: migrationContext,
      identityContext: target,
    );
    if (deviceId == null) return;
    operation.check();
    check();
    await _sessionWrite(
      operation,
      () => _sessionStore.clearLocationMigration(
        userId: accountId,
        deviceId: deviceId,
      ),
      migrationContext: migrationContext,
      identityContext: target,
    );
  }

  Future<void> resetRevokedIdentity() async {
    if (_guestRenewal != null &&
        !await _renewedForIdentityWork(IdentityMutation())) {
      return;
    }
    if (_amneziaKeyRevoked || hasAmneziaProfile) return;
    final SessionOperation operation = _sessionOperation;
    if (!operation.isCurrent ||
        isConnecting ||
        isIdentityBusy ||
        isChangingLocation) {
      return;
    }
    final owner = _work.beginIdentity();
    try {
      final UserProfile? activeProfile = profile;
      if (!isSignedIn || activeProfile == null) return;
      final String? deviceId = currentDeviceId;
      final _IdentityOperation target = _identityScope(deviceId);
      await disconnect();
      operation.check();
      target.check();
      try {
        await _clearLocalIdentity(
          operation,
          target,
          activeProfile.userId,
          deviceId,
        );
        operation.check();
        target.check();
        currentDeviceId = null;
        _resetMigration();
        notice = null;
        _work.releaseIdentity(owner);
        await connect();
        operation.check();
      } on SessionOperationCancelled {
        rethrow;
      } catch (_) {
        operation.check();
        notice = _controllerNotice(
          'identity_renewal_unexpected',
          diagnosticCode: 'APP-IDENTITY · identity_renewal_unexpected',
        );
        notifyListeners();
      }
    } on SessionOperationCancelled {
      return;
    } finally {
      if (_work.releaseIdentity(owner)) {
        if (operation.isCurrent) notifyListeners();
      }
    }
  }

  Future<void> _replaceRevokedLocalIdentity(
    String userId, {
    _MigrationContext? migrationContext,
    required IpActivationAttempt networkAttempt,
  }) async {
    final SessionOperation operation = _sessionOperation;
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    final String? deviceId = currentDeviceId;
    final target = _identityScope(deviceId);
    await _clearLocalIdentity(
      operation,
      target,
      userId,
      deviceId,
      networkAttempt: networkAttempt,
      migrationContext: migrationContext,
    );
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    if (deviceId != null) _removeFromDevices(deviceId);
    // This connection goes on with a new identity: it keeps its owner, that
    // the end of the previous identity's migration would release.
    migrationContext?.connectionOwner = null;
    currentDeviceId = null;
    networkAttempt.deviceId = null;
    networkAttempt.deviceEpoch = _deviceEpoch;
    _resetMigration();
    notice = null;
  }

  Future<void> renewOpenVpnProfile() => ConnectionTiming.run(
    'renewal',
    () async {
      final SessionOperation operation = _sessionOperation;
      if (!operation.isCurrent ||
          isChangingLocation ||
          isConnecting ||
          isIdentityBusy ||
          openVpnRevocation != null) {
        return;
      }
      try {
        final UserProfile? activeProfile = profile;
        final String? deviceId = currentDeviceId;
        if (!isSignedIn ||
            activeProfile == null ||
            token == null ||
            deviceId == null) {
          return;
        }
        final context = _identityScope(deviceId);
        final Object owner = _beginConnectionWork();
        final networkAttempt = _networkAttempt();
        void check() {
          operation.check();
          networkAttempt.check();
          context.check();
        }

        String? renewalLocationId;
        notice = null;
        notifyListeners();
        try {
          // A manual renewal can reconnect the tunnel. A stop while the
          // access rotates must cancel that restart, even in the same session.
          networkAttempt.check();
          if (_accessDueForRenewal) {
            if (!await _renewAccessForOperation()) return;
            networkAttempt.check();
          }
          // Before the tunnel stops: a renewal the API would refuse changes
          // nothing.
          final OpenVpnCertificateStatus certificate = await _tunnel
              .getOpenVpnCertificateStatus(
                accountId: activeProfile.userId,
                deviceId: deviceId,
              );
          check();
          if (certificate.retryAfterSeconds case final int wait) {
            throw _openVpnRequestsHeld(wait);
          }
          // A renewal never moves the device. Its saved selection may already
          // name a move that failed, and the activation carries no location.
          // Check the binding before stopping a tunnel or preparing a new key.
          final DeviceList devices;
          try {
            devices = await _refreshDevicesForConnection(
              identityContext: context,
              networkAttempt: networkAttempt,
            );
          } on ApiNetworkException {
            check();
            await _leaveOpenVpnRenewalPending(activeProfile.userId, deviceId);
            check();
            rethrow;
          }
          check();
          final location = _deviceFromSnapshot(devices, deviceId)?.location;
          if (location == null) {
            throw const _ControllerFailure('openvpn_renewal_unexpected');
          }
          renewalLocationId = location.id;
          await _prepareTunnelRequest(activeProfile.userId, check: check);
          await _refreshIpCapability(networkAttempt, location.id);
          networkAttempt.check();
          _checkProtocolOffered(location.id, VpnProtocol.openVpn);
          await _stopActiveTunnelBeforeChange();
          check();
          await _requireVpnPermission(check);
          final String csr = await _tunnel.getOrCreateOpenVpnCsr(
            accountId: activeProfile.userId,
            deviceId: deviceId,
            renewal: true,
          );
          check();
          final (:activation, :renewal) = await _requestOpenVpnActivation(
            context: context,
            accountId: activeProfile.userId,
            deviceId: deviceId,
            csr: csr,
            renewal: true,
            networkAttempt: networkAttempt,
          );
          check();
          _showIpv4Fallback(networkAttempt, activation.network);
          await _tunnel.connectOpenVpn(
            accountId: activeProfile.userId,
            activation: activation,
            location: location,
            renewal: renewal,
          );
          check();
        } on _OpenVpnRevocationHandled {
          // A new connection is explicit, after confirmed cleanup.
        } on SessionOperationCancelled {
          rethrow;
        } on ApiFailure catch (error) {
          check();
          await _handleSessionFailure(error, operation, owner: owner);
          check();
          _setApiFailureNotice(error);
          if (renewalLocationId == null) return;
          await _refreshAfterCapacityFailure(
            error,
            renewalLocationId,
            check: check,
          );
        } on VpnDisclosureCancelled {
          check();
        } on _ControllerFailure catch (failure) {
          check();
          notice = _controllerFailureNotice(failure);
        } catch (_) {
          check();
          notice = _controllerNotice(
            'openvpn_renewal_unexpected',
            diagnosticCode: 'APP-OVPN-RENEW · renewal_unexpected',
          );
        } finally {
          if (operation.isCurrent && identical(owner, _work.owner)) {
            _releaseConnectionWork();
            notifyListeners();
          }
        }
      } on SessionOperationCancelled {
        return;
      }
    },
  );

  /// A renewal asked for while the API cannot be reached, with no tunnel to
  /// keep: native code prepares the request and keeps it pending, so the
  /// next connection renews the certificate, from the application, the tile
  /// or Android. That connection checks the device's location itself. A live
  /// tunnel is left alone: preparing a request needs its identity free.
  Future<void> _leaveOpenVpnRenewalPending(
    String accountId,
    String deviceId,
  ) async {
    if (tunnelState.phase != VpnRuntimePhase.idle &&
        tunnelState.phase != VpnRuntimePhase.error) {
      return;
    }
    try {
      await _tunnel.getOrCreateOpenVpnCsr(
        accountId: accountId,
        deviceId: deviceId,
        renewal: true,
      );
    } catch (_) {
      // The network failure is the one to report.
    }
  }

  Future<void> signOut() => _signOut();

  /// A retry keeps the causes of the end it completes or joins.
  Future<void> retrySessionTermination() => _terminateSession(cause: null);

  void clearNotice() {
    notice = null;
    notifyListeners();
  }

  /// A new attempt replaces the previous notice, except the clock notice: it
  /// says what the next launch will decide (C4-04).
  void _clearNoticeForAttempt() {
    if (notice?.arguments['code'] != 'device_clock_ahead') notice = null;
  }

  Future<void> retryAccountRestoration() => _retryAccountRestoration();

  Future<void> _retryAccountRestoration({bool throughTunnel = false}) async {
    // A running guest recovery or its Retry-After delay owns the next attempt.
    if (!hasPendingAccountRestoration ||
        isInitializing ||
        isConnecting ||
        isRestoringAccount ||
        isGuestActionBusy ||
        guestRetryAfter != null ||
        !_sessionOperation.isCurrent) {
      return;
    }
    notice = null;
    if (_restoration.offline case final start?) {
      if (!throughTunnel) start.devices = null;
      _withdrawOfflineTarget(start);
    }
    try {
      final bool sessionUnread = _restoration.unreadable;
      if (sessionUnread || _unreadUiPreferences.isNotEmpty) {
        final SessionOperation operation = _sessionOperation;
        final reader = _restoration.beginRead();
        notifyListeners();
        try {
          // First: the restored account prepares the location chosen.
          await _rereadUiPreferences();
          operation.check();
          if (sessionUnread) await _restoreStoredSession(operation);
        } finally {
          // A session end freed it, and another retry may own it since.
          _restoration.endRead(reader);
          _noticeUnreadChoices();
          notifyListeners();
        }
        if (sessionUnread) {
          // These paths may end without _restoreAccount: the catalogue is
          // still owed.
          _reloadCatalogueIfMissing();
          _retryThroughOfflineTunnel();
          return;
        }
      }
      if (_guestRecoveryDeferredHere) {
        await _retryGuestRecovery(asked: true);
        _reloadCatalogueIfMissing();
        notifyListeners();
        return;
      }
      await _restoreAccount(verificationNeeded: _pendingVerificationNeeded);
      _noticeUnreadChoices();
      _retryThroughOfflineTunnel();
    } on SessionOperationCancelled {
      // Logout or another account owns the UI now.
    }
  }

  /// No tunnel is left for [_stopActiveTunnelBeforeChange] to stop: idle, or
  /// an error other than OpenVPN's. An OpenVPN engine whose stop failed can
  /// stay retained in error, and native code refuses a new CSR while it is in
  /// use: it is stopped first (A09-01).
  bool get _tunnelAlreadyStopped {
    final VpnRuntimePhase current = tunnelState.phase;
    return current == VpnRuntimePhase.idle ||
        (current == VpnRuntimePhase.error &&
            tunnelState.protocol != VpnProtocol.openVpn);
  }

  /// No tunnel of this app runs: [_tunnelAlreadyStopped], or an OpenVPN error
  /// native code published once it had released its engine
  /// ([VpnRuntimeState.noTunnelLeft]), even beside a VPN host it keeps
  /// without a tunnel ([VpnRuntimeState.hostWithoutTunnel]: on Android 10+
  /// after a failed connection, a tile's for one; on any version after a
  /// permanent VPN restore that failed for good). That host carries no
  /// traffic: counted as a tunnel, it left a pending migration unfollowed
  /// behind an inert main button (VM campaign of 11/12/2026). The error's
  /// stop (A09-01) cuts nothing and keeps that host under idle, which offers
  /// no stop of it; after such a restore, it also ends the resume record,
  /// already blocked. Known limit, as in 1.1.0 and as
  /// [resumeLocationMigration] does.
  bool get _noTunnelRunning =>
      _tunnelAlreadyStopped ||
      (tunnelState.phase == VpnRuntimePhase.error && tunnelState.noTunnelLeft);

  /// [uncertain]: the tunnel may still run behind an error, whatever its
  /// protocol, and its stop is asked again.
  Future<void> _stopActiveTunnelBeforeChange({bool uncertain = false}) =>
      ConnectionTiming.measure('tunnel.stop_previous', () async {
        final SessionOperation operation = _sessionOperation;
        operation.check();
        // A tunnel can fail while its reconnection prepares: unless native
        // code says that nothing is left of it, it may still run.
        final change = _locationChangeOperation;
        final failedInPlace =
            (change?.tunnelInPlace ?? false) && !_leavesNoTunnel(tunnelState);
        if (_tunnelAlreadyStopped && !uncertain && !failedInPlace) {
          change?.tunnelInPlace = false;
          return;
        }
        // A reconnection keeps its tunnel during preparation, including
        // the certificate read. The catalogue may have changed since then.
        if (change != null && change.tunnelInPlace) {
          change.check();
          _checkProtocolOffered(change.targetLocationId, change.protocol);
        }
        await disconnect(cancelPendingConnection: false);
        operation.check();
        if (tunnelState.phase != VpnRuntimePhase.idle) {
          throw const _ControllerFailure('tunnel_stop_failed');
        }
      });

  /// Stops the tunnel a reconnection kept until now ([_connect]): called just
  /// before what cannot be done beside it.
  Future<void> _stopTunnelInPlace() async {
    if (_locationChangeOperation?.tunnelInPlace ?? false) {
      await _stopActiveTunnelBeforeChange();
    }
  }

  /// After a tunnel change, Android sends the packets of the connections the
  /// API client kept open another way, and the VPN server drops them: the
  /// next request opens its own. The counters of a steady tunnel change
  /// nothing.
  void _renewConnectionsFor(VpnRuntimeState state) {
    final VpnRuntimeState previous = _connectionsState;
    _connectionsState = state;
    if (previous.phase != state.phase ||
        previous.protocol != state.protocol ||
        previous.transport != state.transport ||
        previous.locationId != state.locationId ||
        previous.connectedAt != state.connectedAt ||
        previous.isWireGuardRecovery != state.isWireGuardRecovery) {
      _renewConnections();
    }
  }

  void _renewConnections() {
    if (_api case final ApiConnectionRenewal api) api.renewConnections();
    _diagnostics?.renewConnections();
  }

  void _onTunnelState(VpnRuntimeState state) {
    if (_disposed) return;
    // Also for a state a session end keeps from the screens below.
    _renewConnectionsFor(state);
    _work.observe(state);
    _recordDiagnosticState(state);
    final cleanup = state.openVpnRevocation;
    if (cleanup != null &&
        cleanup.accountId == profile?.userId &&
        cleanup.deviceId == currentDeviceId &&
        !_completedRevocations.contains(_revocationKey(cleanup))) {
      _bindRevocation(cleanup.deviceId, cleanup);
      if (_revocation == null) {
        _completedRevocations.add(_revocationKey(cleanup));
      }
    }
    final SessionTerminationResult? ending = state.sessionTermination;
    // Only an end still in progress carries its cause. A completed expiry
    // must not turn a later voluntary logout into an expiry. During its own
    // end, Dart already knows the causes it asked for: an older bridge that
    // publishes its legacy flag cannot turn an abandoned end into an expiry.
    if (ending != null && !ending.isComplete) {
      if (_ending.task == null) {
        _ending.expired |= ending.sessionExpired;
      }
      sessionTermination = ending;
    } else if (ending != null &&
        _ending.task == null &&
        _session == null &&
        sessionTermination?.inProgress == true) {
      // No request of this controller waits for the end shown in progress:
      // a previous engine asked for it, its cause joined once the end before
      // it was settled, or its answer timed out before native code reported
      // it in progress. This state is what reports it complete.
      _applySessionTermination(ending);
    }
    if (sessionTermination != null) {
      notifyListeners();
      return;
    }
    // The tile or Android may have started the connection whose stealth
    // candidates all failed. While a start of this app is in flight, its
    // exception owns this refresh. Ignore repeated error snapshots.
    final failed =
        !isConnecting &&
        state.phase == VpnRuntimePhase.error &&
        (tunnelState.phase != VpnRuntimePhase.error ||
            tunnelState.messageCode != state.messageCode);
    final exhausted =
        failed && state.messageCode == 'stealth_handshake_timeout';
    final bool countersOnly = _differsOnlyInCounters(tunnelState, state);
    final bool proven =
        state.phase == VpnRuntimePhase.connected &&
        tunnelState.phase != VpnRuntimePhase.connected;
    // A launcher query made before this tunnel started cannot prove that
    // a package Android just skipped has since been reinstalled.
    if (state.skippedExclusions.isNotEmpty &&
        (proven ||
            state.connectedAt != tunnelState.connectedAt ||
            !listEquals(
              state.skippedExclusions,
              tunnelState.skippedExclusions,
            ))) {
      _exclusions.onSkipped();
    } else if (proven) {
      // A start that failed before it may have forgotten some, and only a
      // connected tunnel names them.
      unawaited(_exclusions.refresh());
    }
    if (proven) {
      unawaited(_readPrivateDns());
      _withdrawRestartAdvice(connected: true);
    }
    // The tile or Android starts a tunnel since: that failure is over. Its
    // notice, kept, would hide why this start fails ([_noticeNativeError]).
    if (!isConnecting &&
        !isTunnelActive &&
        state.phase != VpnRuntimePhase.idle &&
        state.phase != VpnRuntimePhase.error) {
      if (connectionFailure != null) notice = null;
      _connectionNotice = null;
    }
    _reviews?._noteTunnelForReview(tunnelState, state);
    // Also for a stop asked outside the application.
    if (!_leavesNoTunnel(tunnelState) && _leavesNoTunnel(state)) {
      _monitor.noteStop();
    }
    tunnelState = state;
    _tunnelSamples.value = state;
    _syncTunnelMetricsTimer();
    _noticeNativeError(state);
    // An active tunnel hid a missing catalogue; a stopped one would show it.
    if (!isTunnelActive && isSignedIn) _reloadCatalogueIfMissing();
    // Entries past their refresh date are asked again, through the tunnel.
    if (proven) {
      _inventory.tunnelProven();
      _refreshStealthAfterConnection();
    }
    if (exhausted) _requestStealthAfterFailure();
    // The tunnel being replaced was stopped elsewhere (the tile, the
    // notification, Android's settings, another VPN) before this controller
    // stopped it: that stop wins, and nothing is started after it.
    if ((_locationChangeOperation?.tunnelInPlace ?? false) &&
        (state.phase == VpnRuntimePhase.idle ||
            state.phase == VpnRuntimePhase.disconnecting ||
            (state.phase == VpnRuntimePhase.error &&
                state.messageCode == 'tun_permission_revoked'))) {
      _cancelLocationChange();
    }
    if (failed &&
        _noteSilentStart(
          state.messageCode,
          state.locationId ?? selectedLocation?.id,
        )) {
      _prepareProfilesInBackground();
    }
    if (!countersOnly) notifyListeners();
    // A tunnel that held a migration's follow may have just ended.
    _followMigrationHeldByTunnel();
  }

  /// Every tunnel sample, for the widgets that show its counters.
  ValueListenable<VpnRuntimeState?> get tunnelSamples => _tunnelSamples;

  // Two samples of the same connected tunnel where only bytes and the latest
  // handshake moved: nothing outside the metrics card depends on them. Any
  // other event still notifies, even when nothing changed, as before.
  static bool _differsOnlyInCounters(VpnRuntimeState a, VpnRuntimeState b) =>
      a.phase == VpnRuntimePhase.connected &&
      b.phase == VpnRuntimePhase.connected &&
      a.protocol == b.protocol &&
      a.transport == b.transport &&
      a.messageCode == b.messageCode &&
      a.connectedAt == b.connectedAt &&
      a.locationId == b.locationId &&
      a.locationName == b.locationName &&
      a.sessionTermination == null &&
      b.sessionTermination == null &&
      a.openVpnRevocation == null &&
      b.openVpnRevocation == null &&
      listEquals(a.ipFamilies, b.ipFamilies) &&
      listEquals(a.excludedApps, b.excludedApps) &&
      listEquals(a.skippedExclusions, b.skippedExclusions) &&
      a.systemProtection.alwaysOn == b.systemProtection.alwaysOn &&
      a.systemProtection.lockdown == b.systemProtection.lockdown &&
      a.systemProtection.resumeState == b.systemProtection.resumeState &&
      a.systemProtection.resumeError == b.systemProtection.resumeError;

  /// Each native error is shown once: a resume snapshot of an error already
  /// shown, then dismissed, does not bring it back; a new error does. An error
  /// that arrives behind another notice is shown once that notice is gone.
  ///
  /// What keeps a recovery from ending (VpnRuntimeState.recoveryIssue: the
  /// entries a stealth recovery lacks, a storage that keeps failing) is no
  /// error, yet it says why the tunnel does not come back: shown once per
  /// recovery, also across its waits for a network, and taken away with the
  /// recovery, which may end on its own (a tunnel proven again). A restore of
  /// the permanent VPN is told the same way, also across the starts it tries.
  void _noticeNativeError(VpnRuntimeState state) {
    final String? issue = state.recoveryIssue;
    final String? code = issue ?? state.messageCode;
    final previous = _shownNativeError;
    if (previous != null &&
        previous.origin != _NativeNoticeOrigin.error &&
        issue != previous.code) {
      // The same recovery, waiting for a network or trying again: its notice,
      // dismissed or not, is not set a second time.
      if (previous.origin == _NativeNoticeOrigin.restore
          ? state.phase == VpnRuntimePhase.preparing ||
                state.phase == VpnRuntimePhase.connecting
          : state.isReconnecting && !state.isSystemRestore) {
        return;
      }
      final AppNotice? shown = notice;
      if (shown != null &&
          shown.titleKey == 'notice.native.title' &&
          shown.arguments['code'] == _nativeLocalizationCode(previous.code)) {
        notice = null;
      }
      _shownNativeError = null;
    }
    // An internal cancellation (a disconnect during an OpenVPN start, for
    // instance) is not an error to show (A11-openvpn-kotlin-01).
    if ((state.phase != VpnRuntimePhase.error && issue == null) ||
        code == null ||
        code == 'session_operation_cancelled') {
      _shownNativeError = null;
      return;
    }
    if (code == _shownNativeError?.code) return;
    // Another notice holds the only slot: nothing is marked, and the next
    // snapshot or event shows the error. The same native notice, already set
    // by a connection or a disconnection, counts as shown.
    final AppNotice? current = _heldNotice;
    if (current != null &&
        !(_isNativeNotice(current) &&
            (current.arguments['code'] == _nativeLocalizationCode(code) ||
                current.arguments['code'] ==
                    _nativeLocalizationCode(code, state.protocol)))) {
      return;
    }
    final origin = switch (issue) {
      null => _NativeNoticeOrigin.error,
      _ when state.isSystemRestore => _NativeNoticeOrigin.restore,
      _ => _NativeNoticeOrigin.recovery,
    };
    _shownNativeError = (code: code, origin: origin);
    notice =
        current ??
        _nativeNotice(
          code,
          protocol: state.protocol,
          record: false,
          retryAt: state.retryAt,
        );
    _connectionNotice = notice;
    if (_unansweredStarts.contains(code)) _adviseRestart(notice);
  }

  void _syncTunnelMetricsTimer() {
    if (!_disposed) _monitor.sync(tunnelState);
  }

  Future<void> _refreshTunnelMetrics() async {
    final requestedFor = tunnelState;
    if (isConnecting || !_monitor.needsSample(requestedFor)) return;
    final revision = _work.revision;
    final refreshed = await _tunnel.getState();
    // An event may have reused the same immutable state during this read.
    if (revision == _work.revision && identical(tunnelState, requestedFor)) {
      _onTunnelState(refreshed);
    }
  }

  /// The notice of a start native code refused, or that ended as one.
  /// Keep an unavailable manual choice selected and explain why it could
  /// not start. An outdated engine requires an app update.
  AppNotice _startFailureNotice(String code, VpnProtocol protocol) {
    if (code != 'stealth_entries_unavailable' ||
        _connectionPreference != ProtocolPreference.stealth ||
        stealthProposable) {
      return _nativeNotice(code, protocol: protocol);
    }
    _recordDiagnosticError(code, protocol: protocol);
    return _controllerNotice(
      stealthUpdateRequired
          ? 'stealth_update_required'
          : 'stealth_preference_unavailable',
    );
  }

  bool _isNativeNotice(AppNotice shown) =>
      shown.titleKey == 'notice.native.title' ||
      shown.titleKey == 'connection.amneziaNoAnswer';

  /// [retryAt] (openvpn_renewal_rate_limited) says when the API accepts the
  /// renewal again: the message then names the time left. AmneziaWG shares
  /// the codes of WireGuard: its own name replaces that one, and only a start
  /// that nothing answered advises another protocol.
  AppNotice _nativeNotice(
    String code, {
    VpnProtocol? protocol,
    bool record = true,
    DateTime? retryAt,
  }) {
    if (record) _recordDiagnosticError(code, protocol: protocol);
    final String localizationCode = _nativeLocalizationCode(code, protocol);
    final bool amneziaSilent =
        protocol == VpnProtocol.amneziaWg &&
        code.contains('timeout') &&
        !code.contains('stop');
    final int milliseconds = retryAt == null
        ? 0
        : retryAt.difference(DateTime.now()).inMilliseconds;
    final int? wait = milliseconds > 0
        ? ((milliseconds + 999) ~/ 1000).clamp(1, ApiRetryAfter.maximumSeconds)
        : null;
    final keys = _permissionRefusalKeys(code);
    return AppNotice(
      titleKey: amneziaSilent
          ? 'connection.amneziaNoAnswer'
          : keys?.title ?? 'notice.native.title',
      messageKey: amneziaSilent
          ? 'connection.amneziaTimeout'
          : keys != null
          ? keys.message
          : wait == null
          ? 'notice.native.message'
          : 'notice.retryAfter',
      arguments: <String, Object?>{
        'code': localizationCode,
        'protocol': _protocolName(protocol),
        if (wait != null) 'seconds': wait,
      },
      diagnosticCode: '${_diagnosticStage(code, protocol)} · $code',
    );
  }

  String _nativeLocalizationCode(String code, [VpnProtocol? protocol]) =>
      switch (code) {
        'wireguard_stop_timeout' when protocol == VpnProtocol.amneziaWg =>
          'tunnel_stop_timeout',
        'openvpn_activation_invalid' ||
        'profile_rejected' ||
        'profile_too_large' ||
        'profile_invalid_encoding' ||
        'profile_forbidden_directive' ||
        'profile_missing_required_directive' ||
        'profile_invalid' ||
        'profile_invalid_remote' ||
        'profile_invalid_address' ||
        'profile_invalid_dns' ||
        'profile_invalid_cipher' ||
        'profile_invalid_ciphers' ||
        'profile_invalid_verification_name' ||
        'profile_invalid_server_name' ||
        'profile_invalid_certificate' ||
        'profile_invalid_ca' ||
        'profile_invalid_tls_crypt_v2' ||
        'profile_invalid_identity_alias' ||
        'invalid_identity_alias' => 'openvpn_profile_rejected',
        'openvpn_certificate_identity_mismatch' ||
        'openvpn_certificate_expiry_mismatch' ||
        'openvpn_migration_certificate_mismatch' ||
        'openvpn_identity_unavailable' ||
        'openvpn_csr_required' ||
        'openvpn_renewal_not_prepared' ||
        'openvpn_renewal_state_invalid' ||
        'openvpn_external_pki_failed' => 'openvpn_identity_inconsistent',
        'openvpn_renewal_required' => 'openvpn_certificate_expired',
        'tun_failed' ||
        'tun_establish_failed' ||
        'tun_plan_rejected' ||
        'tun_establish_exception' => 'tun_configuration_rejected',
        'connection_failed' => 'openvpn_connection_failed',
        // The server pushed an option this client refuses: nothing restarts.
        'openvpn_client_restart' => 'openvpn_feature_unsupported',
        // A server that does not answer, before the first connection.
        'openvpn_reconnect_required' => 'transport_failed',
        'core_unavailable' => 'openvpn_core_unavailable',
        'session_busy' => 'openvpn_operation_pending',
        'openvpn_dynamic_challenge_required' ||
        'openvpn_proxy_credentials_required' => 'openvpn_credentials_required',
        'openvpn_relay_failed' => 'openvpn_proxy_failed',
        'account_id_required' => 'invalid_account_id',
        'activity_destroyed' => 'vpn_permission_request_interrupted',
        'vpn_disclosure_required' => 'vpn_permission_required',
        'secure_storage_corrupt' => 'secure_storage_read_failed',
        'quick_tile_operation_failed' => 'native_operation_failed',
        'quick_tile_profile_unavailable' ||
        'invalid_guest_credential' ||
        'invalid_api_response' => 'invalid_arguments',
        'stealth_entries_invalid' ||
        VpnRuntimeState.stealthRecoveryStalledCode =>
          'stealth_entries_unavailable',
        _ => code,
      };
  String _protocolName(VpnProtocol? protocol) => switch (protocol) {
    VpnProtocol.wireGuard => 'WireGuard',
    VpnProtocol.openVpn => 'OpenVPN',
    VpnProtocol.amneziaWg => 'AmneziaWG',
    null => 'VPN',
  };

  String _diagnosticStage(String code, VpnProtocol? protocol) {
    final bool amnezia = code.startsWith('amneziawg_');
    if (amnezia || code.startsWith('wireguard_')) {
      final String engine = amnezia || protocol == VpnProtocol.amneziaWg
          ? 'AWG'
          : 'WG';
      if (code.contains('stop')) return '$engine-STOP';
      if (code.contains('handshake')) return '$engine-HANDSHAKE';
      if (code.contains('identity') || code.contains('key')) {
        return '$engine-IDENTITY';
      }
      if (code.contains('configuration')) return '$engine-CONFIG';
      if (code.contains('service')) return '$engine-SERVICE';
      return '$engine-START';
    }
    if (code.startsWith('stealth_')) return 'WG-STEALTH';
    if (code == 'cached_profile_unavailable') return 'WG-CACHE';
    if (code.startsWith('tun_')) return 'OVPN-TUN';
    if (code.startsWith('tls_') ||
        code == 'certificate_validation_failed' ||
        code == 'transport_failed') {
      return 'OVPN-TLS';
    }
    if (code.startsWith('profile_') ||
        code.contains('profile') ||
        code.contains('certificate') ||
        code.contains('csr') ||
        code.contains('identity')) {
      return 'OVPN-PROFILE';
    }
    if (code.startsWith('openvpn_') || code == 'connection_failed') {
      if (code.contains('stop')) return 'OVPN-STOP';
      if (code.contains('service')) return 'OVPN-SERVICE';
      return 'OVPN-CORE';
    }
    if (code.contains('permission')) return 'VPN-AUTH';
    if (code.contains('storage')) return 'VPN-STORAGE';
    if (code.contains('stop')) {
      return switch (protocol) {
        VpnProtocol.wireGuard => 'WG-STOP',
        VpnProtocol.openVpn => 'OVPN-STOP',
        VpnProtocol.amneziaWg => 'AWG-STOP',
        null => 'VPN-STOP',
      };
    }
    if (code.contains('bridge') || code.contains('native')) {
      return 'VPN-BRIDGE';
    }
    return 'VPN-STATE';
  }

  /// Temporary unavailability: a later attempt may succeed, so nothing that
  /// belongs to the session is erased or revoked because of it.
  bool _isTransientNativeFailure(NativeVpnException error) =>
      error.code == 'secure_storage_read_failed' ||
      error.code == 'native_bridge_unavailable';

  bool _isTransientFailure(Object error) => switch (error) {
    ApiNetworkException() => true,
    ApiFailure(:final int statusCode) => statusCode == 429 || statusCode >= 500,
    NativeVpnException() => _isTransientNativeFailure(error),
    _ => false,
  };

  void _showSessionExpiredNotice() => _setNotice(
    ApiErrorMessages.fromFailure(
      const ApiException(statusCode: 401, errorCode: 'unauthorized'),
    ),
  );

  void _setNotice(ApiErrorMessage message) {
    if (message.machineCode case final String code) {
      _recordDiagnosticError(
        code,
        domain: 'api',
        httpStatus: message.httpStatus,
      );
      // The server refuses until the address is confirmed: show the
      // confirmation and its resend button, wherever the refusal came from.
      if (code == 'email_verification_required') _noteUnconfirmedAddress();
    }
    notice = AppNotice(
      titleKey: message.titleKey,
      messageKey: message.messageKey,
      arguments: message.arguments,
      diagnosticCode: message.diagnosticCode,
      requestId: message.requestId,
    );
  }

  /// Shows [failure] at once, as before. When it may come from the phone's
  /// network, native code is asked what it sees, and the same notice, still
  /// shown, then says it: no Internet, a captive portal, a network without
  /// Internet, or an API that does not answer from this network. Recorded
  /// once, with the failure's own code. [longLimit]: see
  /// [ApiErrorMessages.fromFailure].
  void _setApiFailureNotice(ApiFailure failure, {bool longLimit = false}) {
    if (_noticeRenewalStorage(failure)) return;
    _setNotice(ApiErrorMessages.fromFailure(failure, longLimit: longLimit));
    if (ApiErrorMessages.networkFailure(failure)) _adviseRestart(notice);
    final Future<NetworkReachability?>? probe = _reachabilityProbe(failure);
    final AppNotice? shown = notice;
    if (probe == null || shown == null) return;
    unawaited(
      probe.then<void>((NetworkReachability? reachability) async {
        if (reachability == null ||
            _disposed ||
            isTunnelActive ||
            !identical(notice, shown)) {
          return;
        }
        final bool suggestStealth =
            reachability == NetworkReachability.online &&
            await _suggestsStealth(failure, selectedLocation?.id);
        // The native read of the advice let other work run meanwhile.
        if (_disposed || isTunnelActive || !identical(notice, shown)) return;
        final ApiErrorMessage message = ApiErrorMessages.fromFailure(
          failure,
          reachability: reachability,
          suggestStealth: suggestStealth,
        );
        final AppNotice refined = AppNotice(
          titleKey: message.titleKey,
          messageKey: message.messageKey,
          arguments: message.arguments,
          diagnosticCode: message.diagnosticCode,
        );
        _refinedNotices[refined] = shown;
        notice = refined;
        notifyListeners();
      }),
    );
  }

  /// The starts of a tunnel that nothing answered.
  static const Set<String> _unansweredStarts = <String>{
    'wireguard_handshake_timeout',
    'stealth_handshake_timeout',
    // Core gives a silent server up before the timeout.
    'openvpn_connection_timeout',
    'openvpn_reconnect_required',
  };

  // The last time native code was asked for that advice.
  Future<void>? _restartAdvice;

  /// [shown] says that nothing answered. Where Android may have kept its
  /// network from the app since its update ([UpdateNetworkProbe]), it then
  /// advises what alone helps: restarting the device. Asked also while a
  /// tunnel of this app tries to connect, which has no network either. The
  /// first answer withdraws it ([_withdrawRestartAdvice]).
  void _adviseRestart(AppNotice? shown) {
    final Object tunnel = _tunnel;
    if (shown == null || isConnected || tunnel is! UpdateNetworkProbe) return;
    unawaited(
      _restartAdvice = tunnel.networkCutByUpdate().then<void>((bool cut) {
        // What the state of the networks made of it since says less.
        final AppNotice? current = notice;
        if (!cut ||
            _disposed ||
            isConnected ||
            (_apiAnswered?.value ?? false) ||
            current == null ||
            !(identical(current, shown) ||
                identical(_refinedNotices[current], shown))) {
          return;
        }
        final AppNotice refined = AppNotice(
          titleKey: current.titleKey,
          messageKey: 'network.cutByUpdate',
          arguments: current.arguments,
          diagnosticCode: current.diagnosticCode,
          requestId: current.requestId,
        );
        _refinedNotices[refined] = shown;
        if (identical(_connectionNotice, current)) _connectionNotice = refined;
        notice = refined;
        notifyListeners();
      }),
    );
  }

  void _onApiAnswered() {
    if (_disposed) return;
    _withdrawRestartAdvice();
    notifyListeners();
  }

  /// A server answers, so Android left the app its network: nothing advises a
  /// restart any more. The failure keeps its own words, unless a tunnel that
  /// connects ends it.
  void _withdrawRestartAdvice({bool connected = false}) {
    const String advice = 'network.cutByUpdate';
    if (notice case final AppNotice shown when shown.messageKey == advice) {
      final AppNotice? own = connected ? null : _refinedNotices[shown];
      if (identical(_connectionNotice, shown)) _connectionNotice = own;
      notice = own;
    }
    if (_guestMessages.message == advice) _guestMessages.message = null;
    if (_billing.messageKey == advice) _billing.messageKey = null;
  }

  /// The same advice for an action that says why it failed outside a notice,
  /// in place of [message], or [message] as it was.
  Future<String?>? _restartAdviceOr(
    ApiFailure error,
    Future<String?>? message,
  ) {
    final Object tunnel = _tunnel;
    if (isConnected ||
        tunnel is! UpdateNetworkProbe ||
        !ApiErrorMessages.networkFailure(error)) {
      return message;
    }
    return () async {
      final String? own = await message;
      return await tunnel.networkCutByUpdate() &&
              !isConnected &&
              !(_apiAnswered?.value ?? false)
          ? 'network.cutByUpdate'
          : own;
    }();
  }

  /// What native code sees of the physical networks after [failure], or
  /// null when that cannot change its message: a failure that does not
  /// come from the network, a platform without the probe, or a tunnel of
  /// this app running or recovering (the API is then reached through it).
  /// The future answers null for a probe that fails or cannot tell.
  Future<NetworkReachability?>? _reachabilityProbe(ApiFailure failure) {
    final Object tunnel = _tunnel;
    if (tunnel is! NetworkReachabilityProbe ||
        !ApiErrorMessages.networkFailure(failure) ||
        isTunnelActive) {
      return null;
    }
    return () async {
      try {
        final NetworkReachability reachability = await tunnel
            .networkReachability();
        return reachability == NetworkReachability.unknown
            ? null
            : reachability;
      } catch (_) {
        return null;
      }
    }();
  }

  /// The message of an account action that failed outside a notice (Google
  /// sign-in, subscription, restoration) when [error] may come from the
  /// phone's network, once native code has said what it sees: no Internet,
  /// a captive portal, a network without Internet, or an API that does not
  /// answer from this network. Null without a probe, as for
  /// [_reachabilityProbe]: the action then keeps its own message. A renewal
  /// the storage of this phone refused names that storage instead.
  Future<String?>? _accountNetworkMessage(Object error) {
    if (error is _RenewalStorageFailure) {
      return Future.value(
        error.storageCode == 'secure_storage_write_failed'
            ? 'guest.storageFull'
            : 'guest.secureStorageError',
      );
    }
    if (error is! ApiFailure) return null;
    return _restartAdviceOr(
      error,
      _reachabilityProbe(error)?.then(
        (NetworkReachability? reachability) => switch (reachability) {
          NetworkReachability.offline => 'network.offline',
          NetworkReachability.captive => 'network.captivePortal',
          NetworkReachability.unvalidated => 'network.unvalidated',
          NetworkReachability.online => 'network.apiUnreachable',
          NetworkReachability.unknown || null => null,
        },
      ),
    );
  }

  /// Advice to choose Automatic or Stealth when the API does not answer
  /// from this network: only while the mode is offered and not chosen, and
  /// only where that choice could start without the API
  /// ([_connectPrepared]): a [failure] of the network itself,
  /// WireGuard chosen, and entries this device keeps, still valid, for
  /// [locationId], as native code reads them now. Whether a WireGuard profile
  /// is ready there is not known here (cached_profile_unavailable).
  Future<bool> _suggestsStealth(ApiFailure failure, String? locationId) async {
    if (failure is! ApiNetworkException ||
        locationId == null ||
        effectiveProtocolPreference != ProtocolPreference.wireGuard ||
        !await _stealthCacheProposable()) {
      return false;
    }
    return effectiveProtocolPreference == ProtocolPreference.wireGuard &&
        _stealth?.cache?.locationId == locationId;
  }

  /// A registered account that manages itself, whose profile says its
  /// address is not confirmed. Guests and redacted profiles have no address.
  bool _unconfirmedAddress(UserProfile account) =>
      account.isPersonal && account.emailVerified == false;

  void _noteUnconfirmedAddress() {
    final UserProfile? account = profile;
    if (account == null || !account.isPersonal) return;
    mayNeedEmailVerification = true;
    _storeVerificationReminder(_sessionOperation, account.userId);
  }

  /// The server accepted this account's device, so it no longer refuses an
  /// address whose status its profile does not tell. An address reported
  /// unconfirmed next to explicit permissions keeps its reminder: a guest
  /// turned personal uses the VPN before confirming it.
  void _settleVerificationReminder(SessionOperation operation) {
    final UserProfile? account = profile;
    if (!mayNeedEmailVerification ||
        account == null ||
        (account.hasSessionCapabilities && _unconfirmedAddress(account))) {
      return;
    }
    mayNeedEmailVerification = false;
    _storeVerificationReminder(operation, account.userId);
  }

  /// Stores the reminder as it stands when its turn comes, behind the work
  /// that changed it: a hint neither delays nor fails a connection, and a
  /// restoration corrects one that could not be written.
  void _storeVerificationReminder(SessionOperation operation, String userId) {
    unawaited(
      ConnectionTiming.unobserved(
        () => _safe<void>(
          _sessionWrite(operation, () async {
            if (profile?.userId != userId) return;
            await _preferences.writeVerificationNeeded(
              userId: userId,
              value: mayNeedEmailVerification,
            );
          }),
        ),
      ),
    );
  }

  AppNotice _controllerNotice(
    String code, {
    Map<String, Object?> arguments = const <String, Object?>{},
    String? diagnosticCode,
  }) {
    if (diagnosticCode != null) _recordDiagnosticError(code, domain: 'client');
    final keys = _permissionRefusalKeys(code);
    return AppNotice(
      titleKey: keys?.title ?? 'notice.controller.title',
      messageKey: keys?.message ?? 'notice.controller.message',
      kind: switch (code) {
        'device_revoked' ||
        'password_reset_sent' ||
        'verification_email_sent' => AppNoticeKind.success,
        'location_migration_pending' ||
        'location_migration_slow' => AppNoticeKind.information,
        _ => AppNoticeKind.error,
      },
      arguments: <String, Object?>{'code': code, ...arguments},
      diagnosticCode: diagnosticCode,
    );
  }

  /// Asks Android for the VPN permission. [check] runs before a refusal is
  /// told: the dialog can outlive the attempt.
  Future<void> _requireVpnPermission(void Function() check) async {
    final bool granted = await ConnectionTiming.measure(
      'permission.android',
      _tunnel.requestVpnPermission,
    );
    check();
    if (!granted) throw _ControllerFailure(await _vpnPermissionRefusal());
  }

  /// Android refuses the VPN permission without asking anything while another
  /// app is the permanent VPN (VM Android 17, 20/11/2026): the refusal is then
  /// not the user's. Native code sees the refusal and publishes its cause
  /// before it answers: asked again here, the question could only see a VPN
  /// that is connected. The reason only chooses the message; the refusal
  /// stands.
  Future<String> _vpnPermissionRefusal() async {
    const String otherVpn = 'vpn_permission_other_vpn';
    try {
      final VpnRuntimeState refused = await _tunnel.getState().timeout(
        const Duration(seconds: 5),
      );
      if (refused.phase == VpnRuntimePhase.error &&
          refused.messageCode == otherVpn) {
        return otherVpn;
      }
    } catch (_) {
      // Unread: the text of a plain refusal says what to check.
    }
    return 'vpn_permission_denied';
  }

  /// The texts of a VPN permission Android did not grant, whoever reports it:
  /// both lead to the permanent VPN of another app, which Android may not tell.
  static ({String title, String message})? _permissionRefusalKeys(
    String code,
  ) => switch (code) {
    'vpn_permission_denied' => (
      title: 'notice.permissionDenied.title',
      message: 'notice.permissionDenied.message',
    ),
    'vpn_permission_other_vpn' => (
      title: 'notice.permissionDenied.title',
      message: 'status.otherVpnDetail',
    ),
    _ => null,
  };

  /// Whether another app's VPN carries this app. Unknown is false: it only
  /// adds to what is said.
  Future<bool> _anotherVpnActive() async {
    final Object tunnel = _tunnel;
    if (tunnel is! ForeignVpnProbe) return false;
    try {
      return await tunnel.anotherVpnActive();
    } catch (_) {
      return false;
    }
  }

  AppNotice _controllerFailureNotice(_ControllerFailure failure) {
    if (failure.code == 'amneziawg_activating') {
      return _amneziaNotice('connection.amneziaActivating');
    }
    if (failure.code == 'amneziawg_configuration_invalid') {
      return _controllerNotice(
        failure.code,
        diagnosticCode: 'APP-LOGIC · invalid_configuration',
      );
    }
    return _controllerNotice(
      failure.code,
      arguments: failure.arguments,
      diagnosticCode: 'APP-LOGIC · ${failure.code}',
    );
  }

  String _migrationTargetLabel([String? target]) {
    final String? targetId = target ?? locationMigration?.targetLocationId;
    if (targetId == null) return '';
    return locations
            .cast<Location?>()
            .firstWhere(
              (Location? location) => location?.id == targetId,
              orElse: () => null,
            )
            ?.displayName ??
        targetId;
  }

  Future<T?> _safe<T>(Future<T> future) async {
    try {
      return await future;
    } catch (_) {
      return null;
    }
  }

  @override
  void notifyListeners() {
    if (_disposed) return;
    _billing.syncAccount();
    _syncGuestHomeAdmission();
    _syncDiagnosticSession();
    super.notifyListeners();
  }

  // A bound method can be unregistered again without retaining a second
  // reference. Each trace captures the account and session it started in.
  ConnectionTimingObserver _timingObserver() {
    final operation = _sessionOperation;
    final account = profile?.userId;
    return (stage, event, duration, status) {
      if (!_disposed &&
          operation.isCurrent &&
          identical(operation, _sessionOperation) &&
          account == profile?.userId) {
        _recordDiagnosticTiming(stage, event, duration, status);
      }
    };
  }

  void _notifyDiagnosticListeners() {
    if (!_disposed) super.notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    _announceAppRequest(false);
    _cancelProfilePreparation();
    _tunnelSamples.dispose();
    _authenticationOwner = null;
    _googleAuth.removeListener(_googleChanged);
    _googleAuth.dispose();
    _guestRecovery.retry.clear();
    _endOfflineStart();
    _billing.removeListener(_guestBillingChanged);
    _billing.removeListener(_smartDnsBillingChanged);
    _billing.dispose();
    if (_diagnostics != null) {
      ConnectionTiming.observerFactories.remove(_timingObserver);
    }
    _diagnostics?.removeListener(_notifyDiagnosticListeners);
    _diagnostics?.dispose();
    _sessionOperation.invalidate();
    _invalidateListRefreshes();
    _resetMigration();
    _monitor.stopSampling();
    _tunnelSubscription.cancel();
    _apiAnswered?.removeListener(_onApiAnswered);
    super.dispose();
  }

  void _invalidateListRefreshes() {
    _connectCatalogueRead = null;
    _catalogue.invalidate();
    _devices.invalidate();
  }
}

/// A delay asked by the API. The app's own clock stops while the phone sleeps
/// and the phone's can be set back: the first to reach the end ends the delay.
final class _ApiWait {
  _ApiWait(Duration now, Duration asked)
    : _until = now + asked,
      _time = DateTime.now().add(asked);

  final Duration _until;
  final DateTime _time;

  Duration left(Duration now) =>
      _time.isAfter(DateTime.now()) ? _until - now : Duration.zero;
}

/// A request held here, never sent, until the delay of the API ends.
final class _DeviceReadDeferred extends ApiException {
  _DeviceReadDeferred(this.left)
    : super(
        statusCode: null,
        errorCode: 'rate_limited',
        retryAfterSeconds:
            (left.inMicroseconds / Duration.microsecondsPerSecond).ceil(),
      );

  final Duration left;

  AppNotice get notice => AppNotice(
    titleKey: 'notice.api.title',
    messageKey: 'notice.retryAfter',
    arguments: {'seconds': retryAfterSeconds},
  );
}

/// All sends of one request share the same two retries, whether the API
/// refused it or the connection broke.
final class _RequestBudget {
  int sent = 0;
  bool get exhausted => sent > VpnAppController._resendPauses.length;
}

/// A local wait cannot retry, expire a session or restrict a profile.
final class _CatalogueDeferred implements Exception {
  const _CatalogueDeferred(this.remaining);

  final Duration remaining;

  AppNotice get notice => AppNotice(
    titleKey: 'nav.locations',
    messageKey: 'notice.retryAfter',
    arguments: {
      'seconds': (remaining.inMicroseconds / Duration.microsecondsPerSecond)
          .ceil(),
    },
  );
}

class _OpenVpnRevocationHandled implements Exception {
  const _OpenVpnRevocationHandled();
}

class _IdentityOperation extends SessionOperation {
  _IdentityOperation(this.session, this.matches);
  final SessionOperation session;
  final bool Function() matches;
  @override
  bool get isCurrent => super.isCurrent && session.isCurrent && matches();
}

class _ControllerFailure implements Exception {
  const _ControllerFailure(
    this.code, {
    this.arguments = const <String, Object?>{},
  });

  final String code;
  final Map<String, Object?> arguments;
}

/// What the storage refused to work that native code still answered.
class _RefusedStep extends NativeVpnException {
  const _RefusedStep(super.code);
}
