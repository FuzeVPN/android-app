import 'dart:async';
import 'dart:convert';
import 'dart:math';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:flutter/foundation.dart'
    show ValueListenable, listEquals, mapEquals, setEquals;
import 'package:flutter/material.dart';

import 'billing_controller.dart';
import 'core/amneziawg.dart';
import 'core/api_exception.dart';
import 'core/connection_timing.dart';
import 'core/diagnostic_schema.dart' show DiagnosticMetadata;
import 'core/diagnostics.dart';
import 'core/dns_filter.dart';
import 'core/excluded_apps.dart';
import 'core/favorite_locations.dart';
import 'core/google_auth.dart';
import 'core/google_credentials.dart';
import 'core/guest_accounts.dart';
import 'core/ip_activation_attempt.dart';
import 'core/models.dart';
import 'core/play_billing.dart';
import 'core/repositories.dart';
import 'core/review_prompt.dart';
import 'core/smart_dns.dart';
import 'core/stealth.dart';
import 'core/storage_retry.dart';
import 'google_auth_controller.dart';
import 'l10n/app_languages.dart';
import 'native_vpn_bridge.dart';

part 'app_controller_ad_blocker.dart';
part 'app_controller_amneziawg.dart';
part 'app_controller_capacity.dart';
part 'app_controller_diagnostics.dart';
part 'app_controller_favorites.dart';
part 'app_controller_google.dart';
part 'app_controller_guest.dart';
part 'app_controller_location_change.dart';
part 'app_controller_offline.dart';
part 'app_controller_preferences.dart';
part 'app_controller_preparation.dart';
part 'app_controller_review.dart';
part 'app_controller_smart_dns.dart';
part 'app_controller_split_tunnel.dart';
part 'app_controller_stealth.dart';

/// How a notice reads: the result of what the user asked, something under
/// way or changed without harm, or a failure.
enum AppNoticeKind { success, information, error }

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
  factory VpnAppController({
    required VpnApiRepository api,
    required SecureSessionStore sessionStore,
    required AppPreferenceStore preferences,
    required VpnTunnelGateway tunnel,
    Future<void> Function(Duration)? migrationDelay,
    Duration Function()? storageClock,
    Future<void> Function(Duration)? stealthDelay,
    int migrationMaxPollAttempts = 45,
    DiagnosticService? diagnostics,
    PlayBillingGateway? billingGateway,
    BillingApiRepository? billingApi,
    GoogleCredentialGateway? googleGateway,
    GooglePendingAuthStore? googlePendingStore,
    GoogleAuthController? googleAuthOverride,
    ValueListenable<bool>? apiAnswered,
  }) => VpnAppController._(
    api,
    sessionStore,
    preferences,
    tunnel,
    migrationDelay ?? ((Duration duration) => Future<void>.delayed(duration)),
    storageClock,
    stealthDelay ?? ((Duration duration) => Future<void>.delayed(duration)),
    migrationMaxPollAttempts,
    diagnostics,
    billingGateway,
    billingApi,
    googleGateway,
    googlePendingStore,
    googleAuthOverride,
    apiAnswered,
  );

  VpnAppController._(
    this._api,
    this._sessionStore,
    this._preferences,
    this._tunnel,
    this._migrationDelay,
    this._storageClock,
    this._stealthDelay,
    this._migrationMaxPollAttempts,
    this._diagnostics,
    PlayBillingGateway? billingGateway,
    BillingApiRepository? billingApi,
    GoogleCredentialGateway? googleGateway,
    GooglePendingAuthStore? googlePendingStore,
    GoogleAuthController? googleAuthOverride,
    this._apiAnswered,
  ) {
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
              allowAutoRestore:
                  _guestActionOwner == null ||
                  identical(_guestActionOwner, _googleGuestOwner),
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
    _diagnostics?.addListener(_diagnosticsChanged);
    if (_sessionStore is SessionRenewalStore) {
      _diagnostics?.sessionRefresher = _freshAccessForDiagnostics;
    }
    if (_diagnostics != null) {
      _timingObserver = () {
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
      };
      ConnectionTiming.observerFactories.add(_timingObserver!);
    }
  }

  final VpnApiRepository _api;
  late final BillingController _billing;
  BillingController get billing => _billing;
  late final GoogleAuthController _googleAuth;
  GoogleAuthController get googleAuth => _googleAuth;
  Object? _googleGuestOwner;
  final SecureSessionStore _sessionStore;
  final AppPreferenceStore _preferences;
  final VpnTunnelGateway _tunnel;
  final Future<void> Function(Duration) _migrationDelay;
  final Duration Function()? _storageClock;
  bool _appRequestAnnounced = false;
  // Monotonic time of the last stop, including one reported by Android.
  Duration? _tunnelStopped;
  Duration _monotonicNow() => _storageClock?.call() ?? StorageRetry.monotonic();

  /// Bounds what a connection waits for the stealth mode (tests replace it).
  final Future<void> Function(Duration) _stealthDelay;
  final int _migrationMaxPollAttempts;
  final DiagnosticService? _diagnostics;

  /// Whether something has answered the API client since the app started.
  final ValueListenable<bool>? _apiAnswered;
  ConnectionTimingObserver Function()? _timingObserver;
  bool _diagnosticsCollecting = false;
  bool _diagnosticsPreferenceSaving = false;
  bool diagnosticsPreferenceFailed = false;
  bool diagnosticsPreparationFailed = false;
  bool diagnosticExportFailed = false;
  int _diagnosticCollectionEpoch = 0;
  int _diagnosticPreferenceEpoch = 0;
  int _diagnosticConsentOrder = 0;
  int _diagnosticManualConsentEpoch = 0;
  Future<void> _diagnosticPreferenceWrites = Future<void>.value();
  Set<String> _favoriteLocationIds = const <String>{};
  Set<String> _savedFavoriteLocationIds = const <String>{};
  Future<void> _favoriteWrites = Future<void>.value();
  Future<void> _uiPreferenceWrites = Future<void>.value();
  final Map<String, int> _uiPreferenceEpochs = {};
  // Choices applied here whose last write failed.
  final Set<String> _unsavedUiPreferences = {};
  // Choices storage refused to read for now: unlike a choice never made, each
  // is read again until it is known or made anew ([_rereadUiPreferences]).
  final Set<String> _unreadUiPreferences = {};
  AppNotice? _unreadChoicesNotice;
  int _favoriteEpoch = 0;
  int _favoriteWritesPending = 0;
  bool favoritesSaveFailed = false;
  bool favoritesLoadFailed = false;
  bool _favoritesLoaded = false;
  Future<void>? _favoriteRead;
  // Split tunneling (app_controller_split_tunnel.dart), as the favorites.
  Set<String> _excludedApps = const <String>{};
  Set<String> _savedExcludedApps = const <String>{};
  Future<void> _excludedAppWrites = Future<void>.value();
  Future<void>? _excludedAppsRead;
  int _excludedAppsEpoch = 0;
  int _excludedAppWritesPending = 0;
  // The packages of the launcher's last answer; null until read.
  Set<String>? _launcherApps;
  // Numbers the launcher queries: only the latest one may say what is gone.
  int _launcherInventory = 0;
  bool _excludedAppsLoaded = false;
  bool excludedAppsLoadFailed = false;
  bool excludedAppsSaveFailed = false;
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
  Timer? _preparationRetry;
  bool _preparationRetryRequired = false;
  bool _deviceListKnown = false;
  // The list in memory may no longer be the server's (_DeviceDoubt), the time
  // since it was last read again for that, and the starts in a row no node
  // answered with the profiles of one device at one location.
  _DeviceDoubt? _deviceDoubt;
  int? _removedDeviceTold;

  /// The [_deviceEpoch] in which the server refused to register this device
  /// without an account ([deviceNeedsAccount]).
  int? _deviceBlockedAt;
  IpActivationAttempt? _deviceAnswerAwaitedBy;
  bool _deviceRereading = false;
  Stopwatch? _deviceReread;
  ({String device, String location, int count})? _silentStarts;

  /// The last read of [deviceList] failed: it shows what was known before.
  bool deviceListMayBeOutdated = false;
  Object? _deviceRemovedIn;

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
  Timer? _tunnelMetricsTimer;
  bool _tunnelMetricsRefreshInFlight = false;
  bool _appInBackground = false;
  int _lifecycleRevision = 0;
  // Google Play review (app_controller_review.dart): its record's read-change-
  // write steps, one at a time, and a stop sent to Android's VPN settings.
  Future<void> _reviewPromptWrites = Future<void>.value();
  bool _reviewAfterStopInSettings = false;
  // Android's VPN settings could not open during this controller's life
  // (vpnSettingsUnavailable).
  bool _vpnSettingsUnavailable = false;
  // Each tunnel sample, counters included. The metrics card listens to it, so
  // a sample that only moves counters (the 1 s poll while connected) no longer
  // rebuilds the whole app.
  final ValueNotifier<VpnRuntimeState?> _tunnelSamples = ValueNotifier(null);
  int _tunnelStateRevision = 0;
  // The tunnel state when the current connection work began, and whether
  // native code has reported another step since (a resume snapshot or a
  // protection refresh repeating that state is not one).
  VpnRuntimeState? _attemptBaseState;
  bool _attemptStateMoved = false;
  // The owner of connection work that starts a tunnel (a connect, a location
  // change, a profile renewal); following a server migration alone is not.
  Object? _tunnelAttemptOwner;
  int _tunnelSnapshotGeneration = 0;
  SessionOperation _sessionOperation = SessionOperation();
  Future<void> _sessionWrites = Future<void>.value();
  Future<void>? _terminationTask;
  Object? _accountRestorationOwner;
  _OfflineStart? _offlineStart;
  bool? _pendingVerificationNeeded;
  bool _disposed = false;
  Object? _guestActionOwner;
  _GuestRetryDelay? _guestRetryDelay;

  // The server's whole delay before the next automatic resume or renewal, when
  // it is longer than the minute that also holds the other guest actions.
  _GuestRetryDelay? _guestRenewalDelay;
  bool get _guestRenewalHeld =>
      _guestRenewalDelay?.deadline.isAfter(DateTime.now()) ?? false;

  /// End of the Retry-After delay that holds guest actions, or the recovery of
  /// the session awaiting its restoration, if any.
  DateTime? get guestRetryAfter =>
      _guestRenewalHeld && _guestRecoveryDeferredHere
      ? _guestRenewalDelay!.deadline
      : _guestRetryDelay?.deadline;
  bool _guestRefreshQueued = false;
  Future<bool>? _guestRefreshTask;
  // The guest token renewal in flight: a session end drops it, and an
  // abandoned renewal that returns late cannot release a newer one.
  _GuestRenewal? _guestRenewal;
  bool get _guestRenewing =>
      _guestAheadStoring || (_guestRenewal?.renewing ?? false);
  // The renewal ahead of the session's end ([_renewGuestAhead]): in flight,
  // its token being stored, and when the next one may start.
  bool _guestAheadPending = false;
  bool _guestAheadStoring = false;
  DateTime? _guestAheadAfter;
  Future<_GuestRecovery>? _guestResumeTask;
  bool get _guestResuming => _guestResumeTask != null;
  // A temporary failure defers automatic guest recovery for the exact session
  // (or the absence of one) it was attempted for, never for a later account.
  _GuestRecoveryDeferral? _guestRecoveryDeferral;
  bool get _guestRecoveryDeferredHere {
    final _GuestRecoveryDeferral? deferral = _guestRecoveryDeferral;
    return deferral != null && identical(deferral.session, _session);
  }

  // A registered admission (this process's, or one stored unscoped), even
  // expired or never restored, is an explicit intent to leave the guest.
  AuthSession? _registeredSession;
  // Set while that intent cannot durably revoke guest recovery: no automatic
  // guest admission may run behind it in this process.
  bool _guestRecoveryBlocked = false;
  _GuestAccessRead? _guestAccessRead;
  // The session whose claim the server accepted, until its personal profile is
  // read. No credential is kept with it.
  Object? _claimedIdentity;
  String? _guestMessage;

  /// The sessions the server opens for this device's guest, by the work each
  /// is for, until that work is done with it.
  final Map<Object, _OpenedGuestSession> _guestSessions = {};
  // What the last failed automatic recovery has shown: its success clears it.
  String? _guestRecoveryMessage;

  /// The last failure of a request of that recovery.
  ApiFailure? _guestRecoveryFailure;
  AppNotice? _guestRecoveryNotice;
  // What native code saw of the networks after the last guest failure.
  NetworkReachability? _guestReachability;
  // Presentation only: a checkout's technical guest session is not yet a home.
  String? _guestHomeUserId;

  /// The guest whose stored home the storage refused to read, for now.
  String? _guestHomeUnread;
  bool get isGuestActionBusy =>
      _guestActionOwner != null ||
      _guestRetryDelay != null ||
      _guestRenewing ||
      _guestResuming;
  String? get guestMessageKey => _guestMessage;

  /// This device is registered no more, and this session cannot register it
  /// again: only an account can.
  bool get deviceNeedsAccount =>
      isSignedIn &&
      _limitedSession &&
      currentDevice == null &&
      _deviceBlockedAt == _deviceEpoch;

  /// The notice shown asks for an account, which may be created or opened at
  /// once: not behind a tunnel that carries nothing any more.
  bool get noticeNeedsAccount =>
      _limitedSession &&
      !isTunnelActive &&
      _accountNotices.contains(notice?.messageKey);
  Future<bool> beginGuestPurchase(PlaySubscriptionPlan plan) =>
      _beginGuestPurchase(plan);
  Future<bool> restoreGuestPurchases() => _restoreGuestPurchases();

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
  int _locationsRefreshGeneration = 0;
  // A non-empty catalogue is published. One that failed or came back empty is
  // loaded again once an account is restored, the app resumes or the tunnel
  // stops (OFFLINE-RESTORE-CATALOGUE-01).
  bool _catalogueLoaded = false;
  // The saved destination outlives a startup catalogue that failed.
  String? _preferredLocationId;
  int _capacityRejectionGeneration = 0;
  final Map<String, int> _capacityRejectedLocations = {};
  int _devicesRefreshGeneration = 0;
  int _locationSelectionGeneration = 0;
  bool _sessionExpired = false;
  // An abandoned automatic admission ends like an expiry in native storage
  // (automatic guest recovery is kept) but without the expiry notice. Only a
  // voluntary end revokes recovery.
  bool _sessionAbandoned = false;
  // Whether one request of the end in progress is voluntary (it revokes guest
  // recovery), and the causes already sent: a later cause joins the same end.
  bool _terminationVoluntary = false;
  final Set<SessionEndCause> _sentEndCauses = <SessionEndCause>{};
  // The server owns the expiry of a session it delivered in this process; the
  // device clock is trusted only for a session read back from storage.
  AuthSession? _issuedSession;
  // A delivered session the device clock already placed in the past: it is
  // never renewed on that clock again, only after a 401 (C4-04).
  AuthSession? _clockAheadSession;
  // The native error already shown (and maybe dismissed since): each error
  // is shown once.
  String? _shownNativeError;
  // The same, while what it says is only why a recovery goes on without ending
  // (VpnRuntimeState.recoveryIssue).
  bool _shownErrorIsRecoveryIssue = false;
  // That recovery is a restore of the permanent VPN (isSystemRestore).
  bool _shownIssueIsOfRestore = false;
  // A transient Keystore read keeps the stored session in place: restoration
  // stays pending until a retry can read it.
  bool _storedSessionUnreadable = false;
  // That session, read but not admitted yet: its account binding, its renewal
  // or its replacement is still awaited. Only a logout uses it.
  AuthSession? _withheldSession;
  bool get _storedSessionPending =>
      _storedSessionUnreadable || _withheldSession != null;
  // The retry reading the stored session again, up to the account it admits.
  Object? _storedSessionReader;
  SessionTerminationResult? sessionTermination;
  int _terminationGeneration = 0;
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
    final _SessionIdentity identity = _identityOf(session)!;
    return identity.renewal == _AccessRenewal.renewable ||
        (_personalSession && _mayOutliveItsAccess(identity));
  }

  // The identity of each session, shared by the renewals of its access token
  // (see _SessionIdentity).
  final Expando<_SessionIdentity> _sessionIdentities =
      Expando<_SessionIdentity>('sessionIdentity');
  // Requests to native code about the access, answered and adopted in order.
  Future<void> _renewals = Future<void>.value();
  // The last of them still under way.
  _AccessRequest? _accessRequest;
  // The renewal asked after a 401, which other 401s to that access join.
  _UnauthorizedRenewal? _unauthorizedRenewal;
  // A native logout not yet written down (_clearNativeSession waits for it).
  Future<void>? _pendingNativeLogout;
  static const Duration _accessRenewalMargin = Duration(minutes: 5);
  static const Duration _renewalWaitLimit = Duration(seconds: 25);

  _SessionIdentity? _identityOf(AuthSession? session) => session == null
      ? null
      : _sessionIdentities[session] ??= _SessionIdentity();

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
      _sessionOperation.isCurrent &&
      identical(operation.lineage, _sessionOperation.lineage);

  // Opens the scope of a new admission, without the expiry of a previous end
  // (a guest token renewal continues its lineage instead). The caller first
  // retires the scope it replaces, if that one is still live.
  void _openSessionScope() {
    _sessionOperation = SessionOperation();
    _sessionExpired = false;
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
  List<Location> locations = const <Location>[];
  Location? selectedLocation;
  DeviceList deviceList = const DeviceList(limit: 2, devices: <VpnDevice>[]);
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
    _identityOf(value)?.adopted = true;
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
      // The certificate shown belongs to the previous device.
      openVpnCertificate = null;
      _certificateReads++;
    }
    _currentDeviceId = value;
  }

  /// Lifetime of this device's stored OpenVPN certificate, for display only:
  /// whether a connection renews it is decided again at that connection, and
  /// by the native reconnections. Null without a stored certificate.
  OpenVpnCertificateStatus? openVpnCertificate;
  int _certificateReads = 0;

  /// Reads the certificate again after anything that can replace it. A failed
  /// read shows nothing; an answer for a previous account or device is dropped.
  Future<void> _refreshOpenVpnCertificate() async {
    final int read = ++_certificateReads;
    final String? account = profile?.userId;
    final String? device = currentDeviceId;
    OpenVpnCertificateStatus? status;
    if (account != null && device != null) {
      try {
        status = await _tunnel.getOpenVpnCertificateStatus(
          accountId: account,
          deviceId: device,
        );
      } catch (_) {
        status = null;
      }
    }
    if (_disposed || read != _certificateReads) return;
    if (status?.notAfter == null) status = null;
    final OpenVpnCertificateStatus? shown = openVpnCertificate;
    if (shown?.phase == status?.phase &&
        shown?.notAfter == status?.notAfter &&
        shown?.renewalPending == status?.renewalPending) {
      return;
    }
    openVpnCertificate = status;
    notifyListeners();
  }

  /// Renewing stops the tunnel, replaces the certificate and reconnects with
  /// OpenVPN: it is offered from a settled state only, like a protocol change.
  bool get canRenewOpenVpnCertificate =>
      !_disposed &&
      !isInitializing &&
      !isAuthenticating &&
      !isRestoringAccount &&
      !isConnecting &&
      !isChangingLocation &&
      !isIdentityBusy &&
      !isRevoking &&
      !isDisconnecting &&
      !isLocationMigrationLocked &&
      openVpnRevocation == null &&
      openVpnCertificate != null &&
      (tunnelState.phase == VpnRuntimePhase.idle ||
          tunnelState.phase == VpnRuntimePhase.error ||
          tunnelState.phase == VpnRuntimePhase.connected) &&
      _renewalLocationOffersOpenVpn;

  /// The device list names a device's location without its protocols: only
  /// the catalogue row tells whether OpenVPN is offered there. A location the
  /// loaded catalogue does not list is left to the server, which refuses the
  /// renewal with its own notice.
  bool get _renewalLocationOffersOpenVpn {
    final Location? device = activeDeviceLocation;
    final Location? location = device ?? selectedLocation;
    if (location == null) return false;
    for (final Location offered in locations) {
      if (offered.id == location.id) {
        return offered.supports(VpnProtocol.openVpn);
      }
    }
    return device != null || location.supports(VpnProtocol.openVpn);
  }

  _MigrationContext? _migrationContext;
  _MigrationContext? _migrationStartRequest;
  // The follow of a pending migration that a running tunnel held at the
  // account's restoration or a guest renewal, or that ended on a request the
  // network lost, and that migration's id ([_followMigrationHeldByTunnel]).
  ({_MigrationContext context, String migrationId})? _heldMigrationFollow;
  OpenVpnRevocationResult? _revocationResult;
  _IdentityOperation? _revocationOperation;
  Future<void>? _revocationTask;
  final Set<String> _completedRevocations = {};
  OpenVpnRevocationResult? get openVpnRevocation =>
      _revocationOperation?.isCurrent == true ? _revocationResult : null;

  // One revoked identity, as remembered once its cleanup is complete.
  static String _revocationKey(OpenVpnRevocationResult revocation) =>
      '${revocation.accountId}/${revocation.deviceId}/${revocation.csrSha256}';

  // The device or the session it was known for is gone.
  void _forgetRevocation() {
    _revocationResult = null;
    _revocationOperation = null;
    _revocationTask = null;
  }

  /// The account, its session (whatever renewal of its access token is
  /// current) and its device binding are still the given ones.
  bool _identityIs(
    String? account,
    _SessionIdentity? session,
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
    final context = _revocationOperation;
    if (result == null || context == null || result.inProgress) return;
    final owner = _IdentityMutation();
    _identityMutation = owner;
    try {
      await _cleanOpenVpnRevocation(context, result);
    } on SessionOperationCancelled {
      // The replacing session or device owns subsequent UI and cleanup.
    } finally {
      if (identical(_identityMutation, owner)) {
        _identityMutation = null;
        if (context.isCurrent) notifyListeners();
      }
    }
  }

  Future<void> _cleanOpenVpnRevocation(
    _IdentityOperation context,
    OpenVpnRevocationResult target,
  ) {
    context.check();
    if (_revocationTask != null) return _revocationTask!;
    _revocationOperation = context;
    _revocationResult = target.waiting();
    notice = null;
    notifyListeners();
    final done = Completer<void>();
    _revocationTask = done.future;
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
        if (result.accountId != target.accountId ||
            result.deviceId != target.deviceId ||
            result.csrSha256 != target.csrSha256) {
          throw const NativeVpnException('invalid_arguments');
        }
        if (result.stale || result.isComplete) {
          _completedRevocations.add(_revocationKey(target));
          _revocationResult = null;
          if (result.isComplete) {
            notice = const AppNotice(
              titleKey: 'openvpnCleanup.title',
              messageKey: 'openvpnCleanup.complete',
              kind: AppNoticeKind.success,
            );
          }
        } else {
          _revocationResult = result;
        }
        done.complete();
      } catch (error, stack) {
        if (!context.isCurrent) {
          done.completeError(const SessionOperationCancelled(), stack);
        } else {
          _revocationResult = OpenVpnRevocationResult(
            accountId: target.accountId,
            deviceId: target.deviceId,
            csrSha256: target.csrSha256,
            tunnelStopped: _revocationResult?.tunnelStopped ?? false,
            storageError: 'openvpn_identity_clear_failed',
          );
          done.complete();
        }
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

  int _networkAttemptEpoch = 0;

  IpActivationAttempt _networkAttempt() {
    final epoch = ++_networkAttemptEpoch;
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
          epoch == _networkAttemptEpoch &&
          location == selectedLocation?.id &&
          preference == protocolPreference &&
          _identityIs(account, session, attempt.deviceId, attempt.deviceEpoch),
    );
  }

  Future<void> _refreshIpCapability(
    IpActivationAttempt attempt,
    String locationId, {
    bool amnezia = false,
  }) => ConnectionTiming.measure('prepare.capabilities', () async {
    attempt.check();
    final SessionOperation operation = _sessionOperation;
    final int generation = ++_locationsRefreshGeneration;
    final int capacityGeneration = _capacityRejectionGeneration;
    isLoadingLocations = true;
    notifyListeners();
    try {
      // The first request of a change of location, just after its tunnel
      // stopped. Lost, it ended an AmneziaWG change for good and cost the
      // other protocols their IPv6 (VM campaign of 14/12, D3).
      final received = await _resendAfterTunnelStop(
        _api.locations,
        check: attempt.check,
        directRead: true,
      );
      attempt.check();
      if (generation == _locationsRefreshGeneration) {
        _setCatalogue(_filterCapacityRejections(received, capacityGeneration));
      }
      final matching = received.where((item) => item.id == locationId);
      if (amnezia) {
        final offered = matching.firstOrNull;
        if (generation == _locationsRefreshGeneration && offered != null) {
          selectedLocation = offered;
        }
        if (offered == null || !offered.supports(VpnProtocol.amneziaWg)) {
          throw const _ControllerFailure('protocol_unavailable_at_location');
        }
        attempt.requestIpv6 = offered.supportsAmneziaIpv6;
      } else {
        final offered = matching.firstOrNull;
        // The choice follows the row just published: the next refusal then
        // comes at once, and the screens show what the location still offers.
        if (generation == _locationsRefreshGeneration &&
            offered != null &&
            selectedLocation?.id == locationId) {
          selectedLocation = offered;
        }
        attempt.requestIpv6 = offered?.supportsIpv6 ?? false;
      }
    } on ApiFailure {
      attempt.check();
      if (amnezia) rethrow;
      // Omission preserves an existing device's family choice on the server.
      attempt.requestIpv6 = false;
    } finally {
      if (!_disposed &&
          operation.isCurrent &&
          generation == _locationsRefreshGeneration) {
        isLoadingLocations = false;
        notifyListeners();
      }
    }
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
  }) async {
    const window = Duration(seconds: 5);
    final change = _locationChangeOperation;
    final moveStop = directRead ? change?.openVpnMoveStop : null;
    for (var sent = 0; ; sent++) {
      AuthSession? sentWith;
      try {
        return await _resendPassingRefusal(
          () {
            // A refusal can defer the next send beyond the stop window.
            sentWith = moveStop != null && _monotonicNow() - moveStop <= window
                ? _session
                : null;
            return send();
          },
          check: check,
          harmless: directRead,
        );
      } on ApiNetworkException catch (error) {
        check();
        final stopped = _tunnelStopped;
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
        if (sent == _resendPauses.length ||
            stopped == null ||
            (_monotonicNow() - stopped > window && !lateLoss) ||
            error.code == 'network_timeout' ||
            error.clientDefect ||
            !(repeatable || _neverSent(error))) {
          rethrow;
        }
        await _migrationDelay(_resendPauses[sent]);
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
  }) async {
    final Duration Function() clock = _storageClock ?? StorageRetry.monotonic;
    for (var sent = 0; ; sent++) {
      final Duration since = clock();
      try {
        return await send();
      } on ApiException catch (error) {
        // A relay needs fifteen seconds to say that the server behind it is
        // off: heard once, that is enough. What the API names is asked again
        // however long it held the request: it waits for its nodes itself.
        final bool quick = clock() - since <= const Duration(seconds: 5);
        final Duration? pause = sent == _resendPauses.length
            ? null
            : _passingRefusalPause(error, sent, harmless: harmless && quick);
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

  /// The locations offered, asked again while the API only refuses for a
  /// moment.
  Future<List<Location>> _readLocations({required void Function() check}) =>
      _resendPassingRefusal(_api.locations, check: check, harmless: true);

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

    final bool renews;
    try {
      return (
        activation: await _sendOpenVpnActivation(
          context: context,
          accountId: accountId,
          deviceId: deviceId,
          csr: csr,
          renewal: renewal,
          networkAttempt: networkAttempt,
        ),
        renewal: renewal,
      );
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
    return (
      activation: await _sendOpenVpnActivation(
        context: context,
        accountId: accountId,
        deviceId: deviceId,
        csr: newKey,
        renewal: renews,
        networkAttempt: networkAttempt,
      ),
      renewal: renews,
    );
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
  /// that arrives after a cancellation is kept too.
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
        return await _authorized(
          (access) => renewal
              ? _api.renewOpenVpnProfile(
                  token: access,
                  deviceId: deviceId,
                  csrPem: csr,
                  requestIpv6: ipv6,
                )
              : _api.createOpenVpnProfile(
                  token: access,
                  deviceId: deviceId,
                  csrPem: csr,
                  requestIpv6: ipv6,
                ),
          check: check,
        );
      } on ApiFailure catch (error) {
        final int seconds = error.retryAfterSeconds ?? 0;
        if (error.statusCode == 429 &&
            error.code == 'rate_limited' &&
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
        (ipv6) => _resendAfterTunnelStop(() => send(ipv6), check: check),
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

  Object? _connectionOwner;
  // The last connection work that only followed a pending migration.
  Object? _migrationFollowOwner;

  /// Completed when that work ends, for what has to wait for it.
  Completer<void>? _connectionReleased;
  _LocationChangeOperation? _locationChangeOperation;
  int _disconnectsInFlight = 0;
  // The identity work in flight (a device revocation, an identity reset or a
  // revoked OpenVPN identity cleanup): the object itself is its ownership.
  _IdentityMutation? _identityMutation;
  // The same work, asked for while the session is being renewed: shown at once,
  // it owns nothing yet ([_renewedForIdentityWork]).
  _IdentityMutation? _identityAwaiting;
  bool get isIdentityBusy =>
      _identityMutation != null ||
      _identityAwaiting != null ||
      _connectionOwner != null;
  DeviceLocationMigration? get locationMigration {
    final _MigrationContext? context = _migrationContext;
    return context != null && context.isCurrent ? context.value : null;
  }

  Object _beginConnectionWork() {
    final Object owner = Object();
    _connectionOwner = owner;
    isConnecting = true;
    if (_connectionPreference == ProtocolPreference.automatic) {
      _stealth?.hurry();
    }
    _announceAppRequest(true);
    _attemptBaseState = tunnelState;
    _attemptStateMoved = false;
    return owner;
  }

  /// Tells native code that connection work of the application begins or
  /// ends, for the quick tile: between the stop of a tunnel and the command
  /// that starts the next one (a change of location or of protocol), it
  /// would offer the profile being replaced. Calls leave in order and their
  /// answers are not awaited: a tile that could not be told changes nothing
  /// here.
  void _announceAppRequest(bool pending) {
    if (_appRequestAnnounced == pending) return;
    _appRequestAnnounced = pending;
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
    _connectionOwner = null;
    isConnecting = false;
    _connectionReleased?.complete();
    _connectionReleased = null;
    _announceAppRequest(false);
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
        identical(previous!.connectionOwner, _connectionOwner)) {
      _releaseConnectionWork();
    }
  }

  _MigrationContext _migrationScope() {
    _sessionOperation.check();
    final String? userId = profile?.userId;
    final _SessionIdentity? identity = _identityOf(_session);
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
        !identical(reason, _guestRecoveryNotice) &&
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
  bool isLoadingLocations = false;
  bool isLoadingDevices = false;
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

  bool isConnecting = false;
  bool get isRevoking =>
      (_identityMutation ?? _identityAwaiting)?.revokesDevice ?? false;
  bool mayNeedEmailVerification = false;

  bool get isRestoringAccount =>
      _accountRestorationOwner != null || _storedSessionReader != null;
  bool get hasPendingAccountRestoration =>
      (_session != null || _storedSessionPending) && !isSignedIn;
  bool get isSignedIn =>
      _session != null && profile != null && !isRestoringAccount;
  bool get canShowHome =>
      isSignedIn &&
      (profile?.isGuest == false || _guestHomeUserId == profile?.userId);
  String? get token => _session?.accessToken;

  /// Opaque identity of the current session. A renewal of its access token
  /// keeps it; any other session, even with an equal token, has another one.
  Object? get sessionIdentity => _identityOf(_session);
  bool get isTunnelActive =>
      tunnelState.phase != VpnRuntimePhase.idle &&
      tunnelState.phase != VpnRuntimePhase.error;
  bool get isConnected => tunnelState.phase == VpnRuntimePhase.connected;
  bool get isDisconnecting => _disconnectsInFlight > 0;
  bool get isStartingLocationMigration =>
      _migrationStartRequest?.isAccountCurrent ?? false;
  bool get canSelectProtocol =>
      !isInitializing && !isRestoringAccount && _connectionSettled;

  /// Nothing under way decides which tunnel runs, or that one does.
  bool get _connectionSettled =>
      !_disposed &&
      !isAuthenticating &&
      !isConnecting &&
      !isChangingLocation &&
      !isIdentityBusy &&
      !isRevoking &&
      !isDisconnecting &&
      !isTunnelActive &&
      !isLocationMigrationLocked;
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
    final bool startsTunnel =
        isChangingLocation ||
        (_connectionOwner != null &&
            identical(_connectionOwner, _tunnelAttemptOwner));
    if (!startsTunnel) return phase;
    final VpnRuntimeState? base = _attemptBaseState;
    if (phase == VpnRuntimePhase.idle ||
        (phase == VpnRuntimePhase.error &&
            isConnecting &&
            !_attemptStateMoved &&
            base != null &&
            _sameRuntimeStep(tunnelState, base))) {
      return VpnRuntimePhase.preparing;
    }
    return phase;
  }

  // The controller records its own start failures without a protocol, while
  // native code keeps the same error with one: a missing protocol matches.
  static bool _sameRuntimeStep(VpnRuntimeState a, VpnRuntimeState b) =>
      a.phase == b.phase &&
      a.messageCode == b.messageCode &&
      (a.protocol == null || b.protocol == null || a.protocol == b.protocol);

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
  bool get hasBlockedLocationMigration =>
      locationMigration?.status == LocationMigrationStatus.blocked;
  bool get supportsSystemProtectionSettings =>
      _tunnel is VpnSystemProtectionGateway;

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
  SystemVpnProtection get systemProtection => tunnelState.systemProtection;

  Location? get activeDeviceLocation => currentDevice?.location;

  /// The loaded catalogue does not list the selected location, kept as the
  /// one of this device or of a refused attempt: shown as unavailable.
  bool get selectedLocationUnlisted =>
      _catalogueLoaded &&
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
      unawaited(_initializeExcludedApps());
      await _initializeFavorites();
      operation.check();
      final String? savedTheme = await _readUiPreference('theme');
      operation.check();
      themeMode = _themeModeFrom(savedTheme);
      final String? savedLocale = await _readUiPreference('locale');
      operation.check();
      locale = _supportedLocale(savedLocale);
      // The startup page lasts as long as the API stays silent: nothing else
      // may tell it these choices before the end.
      notifyListeners();
      // Not read, the language of the notifications stays the last one known.
      if (!_unreadUiPreferences.contains('locale')) {
        await _syncNotificationLocale();
        operation.check();
      }
      final String? savedProtocol = await _readUiPreference('protocol');
      operation.check();
      protocolPreference = ProtocolPreference.fromStorage(savedProtocol);
      final String? savedLocation = await _readUiPreference('location');
      operation.check();
      _preferredLocationId = savedLocation;
      final VpnRuntimeState? restoredState = await _safe<VpnRuntimeState?>(
        _tunnel.getState(),
      );
      operation.check();
      tunnelState = restoredState ?? tunnelState;
      if (_tunnel is AmneziaNativeGateway) {
        await _safe<bool>(_amneziaEngineLinked());
        operation.check();
      }
      await refreshSystemProtection(notify: false);
      operation.check();
      final SessionTerminationResult? pending = tunnelState.sessionTermination;
      _sessionExpired = _sessionExpired || (pending?.sessionExpired ?? false);
      if (pending != null && !pending.isComplete) {
        sessionTermination = pending;
        // Joining a native end adds no intent of its own: an expiry stays an
        // expiry, and only a voluntary request already made revokes recovery.
        if (pending.inProgress) {
          await _terminateSession(
            expired: pending.sessionExpired,
            abandoned: !pending.sessionExpired,
          );
        }
        return;
      }
      _syncTunnelMetricsTimer();
      // Nor the tunnel just read, which that page shows and can stop.
      notifyListeners();
      // The public catalogue is requested before the stored account and
      // published after it: the startup page lasts the longer of the two
      // requests, not their sum.
      final Future<void> Function() publishCatalogue = _startStartupCatalogue(
        savedLocation,
      );
      try {
        if (!await _restoreStoredSession(operation)) return;
      } finally {
        if (_unreadUiPreferences.isNotEmpty) await _rereadUiPreferences();
        await publishCatalogue();
      }
      if (_session == null && pending?.isComplete == true && _sessionExpired) {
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

  /// Reads and restores the stored session, at startup or when a retry follows
  /// a transient Keystore read. Returns false while it stays unreadable.
  Future<bool> _restoreStoredSession(SessionOperation operation) async {
    AuthSession? savedSession;
    try {
      savedSession = await _sessionStore.readSession();
    } catch (error) {
      operation.check();
      if (error is NativeVpnException && _isTransientNativeFailure(error)) {
        // Temporary unavailability: erase and revoke nothing; retry later.
        _storedSessionUnreadable = true;
        notice = _nativeNotice(error.code);
        return false;
      }
      // A proven corruption is erased, without revoking guest recovery. The
      // user is told why this account or subscription is gone: the message
      // outlives this abandoned end, until a session is opened.
      _storedSessionUnreadable = false;
      _guestMessage = _guestRecoveryMessage = 'guest.storageLost';
      await _terminateSession(abandoned: true);
      return true;
    }
    operation.check();
    _storedSessionUnreadable = false;
    _withheldSession = savedSession;
    if (savedSession != null) {
      final bool? registered = await _storedSessionIsRegistered();
      operation.check();
      if (registered == null) {
        // A transient read decides nothing: neither "not registered" (it
        // could resume the guest) nor an end. The retry reads both again.
        _storedSessionUnreadable = true;
        notice = _nativeNotice('secure_storage_read_failed');
        return false;
      }
      if (registered) _registeredSession = savedSession;
    }
    // An account session read back is renewed by native code before its
    // expiry is judged: a renewable session outlives its one-hour access.
    var renewalRefused = false;
    if (savedSession != null &&
        !identical(savedSession, _registeredSession) &&
        _renewalStore != null &&
        _accessExpiring(savedSession) &&
        (!savedSession.expiresAt.isAfter(DateTime.now()) ||
            !_googleAuth.hasPendingIntent)) {
      final _SessionIdentity identity = _identityOf(savedSession)!;
      // Held while its renewal is asked: a prepared tunnel may start from it.
      _session = savedSession;
      _beginOfflineStart(savedSession);
      _offerAfterSilence();
      final (outcome, renewal) = await _askRenewal(
        identity,
        upgrade: false,
        wanted: () => !_disposed,
      );
      operation.check();
      if (renewal != null) {
        _sessionIdentities[renewal.session] = identity;
        savedSession = renewal.session;
      }
      if (outcome.isTemporary &&
          !savedSession.expiresAt.isAfter(DateTime.now())) {
        // A temporary failure keeps the session pending, with a retry.
        _withheldSession = null;
        _session = savedSession;
        _noticeRenewalUnavailable(outcome);
        _beginOfflineStart(savedSession);
        await _findTunnelWithoutRenewal(outcome);
        operation.check();
        return true;
      }
      renewalRefused = outcome == _Freshness.refused;
    }
    // Once native code reported it renewable, the device clock never ends it:
    // the server's dates prevail (_sessionLive).
    if (savedSession != null && !renewalRefused && _sessionLive(savedSession)) {
      _session = savedSession;
      _beginOfflineStart(savedSession);
      await _restoreAccount(notify: false);
    } else if (savedSession != null &&
        identical(savedSession, _registeredSession)) {
      // An expired registered admission never resumes the guest behind it.
      // If recovery cannot be revoked now, the session stays stored and the
      // next launch retries; nothing is purged meanwhile.
      if (await _confirmGuestOptOut(operation)) {
        await _terminateSession(expired: true);
      }
    } else if (savedSession != null) {
      await _settleExpiredSession(savedSession, operation);
    } else {
      await _resumeGuestSession(operation);
      operation.check();
      // Without any session only a live orphan tunnel needs a confirmed stop.
      // It is abandoned work, not a logout: guest recovery stays available.
      if (_session == null && isTunnelActive) {
        await _terminateSession(abandoned: true);
      }
    }
    _withheldSession = null;
    return true;
  }

  /// Settles [expired], a session not restored yet that nothing renews and
  /// that no registered admission opened: the guest behind it resumes with its
  /// durable credential, otherwise the session ends as an expiry.
  Future<void> _settleExpiredSession(
    AuthSession expired,
    SessionOperation operation,
  ) async {
    _endOfflineStart();
    final _GuestRecovery recovery = await _resumeGuestSession(
      operation,
      previous: expired,
    );
    if (_guestRecoveryRefused(recovery, operation, expired)) {
      await _terminateSession(expired: true);
    }
  }

  /// Settles a guest recovery attempted behind [previous], the stored or
  /// refused session it would replace. An admitted or committed recovery owns
  /// its own session, pending restoration and retry. A temporary failure
  /// keeps [previous] pending, with a notice. Returns true when the recovery
  /// was refused or could not run: the caller ends [previous] as an expiry.
  bool _guestRecoveryRefused(
    _GuestRecovery recovery,
    SessionOperation operation,
    AuthSession previous,
  ) {
    switch (recovery) {
      case _GuestRecovery.admitted || _GuestRecovery.pending:
        return false;
      case _GuestRecovery.deferred:
        operation.check();
        _session = previous;
        _noticeGuestUnavailable();
        return false;
      case _GuestRecovery.busy ||
          _GuestRecovery.refused ||
          _GuestRecovery.denied:
        operation.check();
        return true;
    }
  }

  /// Null while a transient read leaves it unknown. A binding that can never
  /// be read again (secure_storage_corrupt) counts as registered: it never
  /// lets the guest resume behind a possible explicit sign-in.
  Future<bool?> _storedSessionIsRegistered() async {
    final store = _sessionStore;
    if (store is! PendingAdmissionStore) return false;
    try {
      return await (store as PendingAdmissionStore)
          .readStoredSessionIsPendingAdmission();
    } on NativeVpnException catch (error) {
      return _isTransientNativeFailure(error) ? null : true;
    } catch (_) {
      return null;
    }
  }

  /// Null while a transient read leaves the guest recovery marker unknown.
  Future<bool?> _readGuestAutoResume() async {
    final GuestCredentialStore? store = _guestStore;
    if (store == null) return false;
    try {
      return await store.readGuestAutoResume();
    } on NativeVpnException catch (error) {
      return _isTransientNativeFailure(error) ? null : false;
    } catch (_) {
      return false;
    }
  }

  /// Ending a registered session never resumes the guest behind it: a recovery
  /// still enabled is revoked again first. While that write fails, automatic
  /// guest admission stays blocked, with a notice, and nothing is purged.
  Future<bool> _confirmGuestOptOut(SessionOperation operation) async {
    final guestStore = _guestStore;
    if (guestStore == null) return true;
    try {
      if (await guestStore.readGuestAutoResume()) {
        operation.check();
        await _sessionWrite(
          operation,
          () => guestStore.writeGuestAutoResume(false),
        );
      }
      operation.check();
      _guestRecoveryBlocked = false;
      return true;
    } on NativeVpnException catch (error) {
      operation.check();
      _guestRecoveryBlocked = true;
      notice = _nativeNotice(error.code);
      return false;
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

  // What the last failed read of each list said. The next one that succeeds
  // withdraws it, and no other notice.
  AppNotice? _catalogueNotice;
  AppNotice? _devicesNotice;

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
  }) async {
    final SessionOperation operation = _sessionOperation;
    if (_disposed || !operation.isCurrent) return;
    final int generation = ++_locationsRefreshGeneration;
    final int capacityGeneration = _capacityRejectionGeneration;
    final int selectionGeneration = _locationSelectionGeneration;
    bool isCurrent() =>
        !_disposed &&
        operation.isCurrent &&
        generation == _locationsRefreshGeneration;
    isLoadingLocations = true;
    if (notify) notifyListeners();
    try {
      final List<Location> received = await _readLocations(
        check: () {
          if (!isCurrent()) throw const SessionOperationCancelled();
        },
      );
      if (!isCurrent()) return;
      _publishLocations(
        received,
        capacityGeneration: capacityGeneration,
        selectionGeneration: selectionGeneration,
        savedLocation: savedLocation,
        keepSelection:
            keepSelection || isConnecting || isLocationMigrationLocked,
      );
    } on SessionOperationCancelled {
      // A newer catalogue, or another session, took over during a pause.
    } on ApiFailure catch (error) {
      if (!isCurrent()) return;
      if (!quiet) {
        _setApiFailureNotice(error);
        _catalogueNotice = notice;
      }
    } finally {
      if (isCurrent()) {
        isLoadingLocations = false;
        if (notify) notifyListeners();
      }
    }
  }

  // Every catalogue this controller publishes: an empty one, whatever emptied
  // it, is not a loaded catalogue.
  void _setCatalogue(List<Location> value) {
    locations = value;
    _catalogueLoaded = value.isNotEmpty;
  }

  void _publishLocations(
    List<Location> received, {
    required int capacityGeneration,
    required int selectionGeneration,
    required String? savedLocation,
    required bool keepSelection,
  }) {
    _setCatalogue(_filterCapacityRejections(received, capacityGeneration));
    if (_catalogueLoaded) {
      _withdrawNotice(_catalogueNotice);
      _catalogueNotice = null;
    }
    final bool selectionChanged =
        selectionGeneration != _locationSelectionGeneration;
    // Another location may stand in for the one the user chose, for as long as
    // the catalogue does not list it: kept after that, it would move the
    // device to a server nobody chose. Under a tunnel, the location shown
    // stays that of the tunnel.
    final bool chosenAgain =
        !keepSelection &&
        !isTunnelActive &&
        locations.any((location) => location.id == _preferredLocationId);
    final String? preferredId = selectionChanged
        ? selectedLocation?.id
        : savedLocation ??
              (chosenAgain ? _preferredLocationId : null) ??
              selectedLocation?.id ??
              _preferredLocationId;
    final Location? registered = _amneziaTiedLocation(preferredId);
    selectedLocation = locations.cast<Location?>().firstWhere(
      (Location? location) => location?.id == preferredId,
      // A catalogue cannot replace an explicit newer choice or the target of
      // ongoing connection/migration work. An omitted target is no longer a
      // selectable row, but that omission does not cancel or restart work.
      orElse: () => selectionChanged || keepSelection
          ? selectedLocation
          : locations.isEmpty
          ? null
          : registered ?? locations.first,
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
    final Location? tied = _amneziaTiedLocation(_preferredLocationId);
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
    final int capacityGeneration = _capacityRejectionGeneration;
    final int selectionGeneration = _locationSelectionGeneration;
    final bool keepSelection = isConnecting || isLocationMigrationLocked;
    final int terminationGeneration = _terminationGeneration;
    int? generation;
    final Future<List<Location>> request = Future<List<Location>>.sync(
      () => _readLocations(
        check: () {
          if (_disposed ||
              (generation != null &&
                  generation != _locationsRefreshGeneration)) {
            throw const SessionOperationCancelled();
          }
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
      generation = ++_locationsRefreshGeneration;
      bool isCurrent() =>
          !_disposed && generation == _locationsRefreshGeneration;
      isLoadingLocations = true;
      try {
        final List<Location> received = await request;
        if (!isCurrent()) return;
        _publishLocations(
          received,
          capacityGeneration: capacityGeneration,
          selectionGeneration: selectionGeneration,
          savedLocation: savedLocation,
          keepSelection: keepSelection,
        );
      } on ApiFailure catch (error) {
        // The restoration's notice, or the end that cleared it, wins as it
        // did when this failure was reported first.
        if (isCurrent() &&
            notice == null &&
            terminationGeneration == _terminationGeneration) {
          _setApiFailureNotice(error);
          _catalogueNotice = notice;
        }
      } catch (_) {
        // Like a failure: a later restoration, resume or refresh loads it.
      } finally {
        if (isCurrent()) {
          isLoadingLocations = false;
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
        _catalogueLoaded &&
        selectedLocation?.supports(_connectionPreference.engine) == false;
    if (_disposed ||
        (_catalogueLoaded && !withoutProtocol) ||
        isLoadingLocations ||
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
    if (sessionTermination != null ||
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
        final AuthSession session = await _resendPassingRefusal(
          () => _api.login(email: email, password: password),
          check: operation.check,
        );
        received = session;
        operation.check();
        onCredentialsAccepted?.call();
        final bool restored = await _setSession(
          session,
          verificationNeeded: false,
        );
        operation.check();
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

  /// [onCredentialsAccepted]: as for [signIn], once the account is created.
  Future<bool> register(
    RegisterAccountRequest request, {
    VoidCallback? onCredentialsAccepted,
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
        final RegistrationResult registration = await _resendPassingRefusal(
          () => _api.register(request),
          check: operation.check,
        );
        received = registration;
        operation.check();
        onCredentialsAccepted?.call();
        final bool restored = await _setSession(
          registration,
          verificationNeeded: true,
        );
        operation.check();
        if (restored && !registration.verificationEmailSent) {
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

  Future<void> refreshDevices() => _refreshDevices();

  /// [quiet]: a read the user did not ask for, whose failure is not shown.
  Future<void> _refreshDevices({bool quiet = false}) async {
    if (_accessDueForRenewal && !await _renewAccessForOperation()) return;
    final SessionOperation operation = _sessionOperation;
    if (_disposed || !operation.isCurrent) return;
    try {
      if (token == null) return;
      final int generation = ++_devicesRefreshGeneration;
      bool isCurrent() =>
          !_disposed &&
          operation.isCurrent &&
          generation == _devicesRefreshGeneration;
      isLoadingDevices = true;
      notifyListeners();
      final doubt = _settleableDoubt;
      try {
        final DeviceList received = await _resendPassingRefusal(
          () => _authorized(_api.listDevices, check: operation.check),
          check: () {
            if (!isCurrent()) throw const SessionOperationCancelled();
          },
          harmless: true,
        );
        operation.check();
        if (!isCurrent()) return;
        final previous = currentDevice;
        _publishDevices(received, doubt);
        _withdrawNotice(_devicesNotice);
        _devicesNotice = null;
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
        if (!isCurrent()) return;
        deviceListMayBeOutdated = true;
        if (quiet) {
          _schedulePreparationRetry(error);
          return;
        }
        _setApiFailureNotice(error);
        _devicesNotice = notice;
      } finally {
        if (isCurrent()) {
          isLoadingDevices = false;
          notifyListeners();
        }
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
    if (location.id != selectedLocation?.id) _cancelProfilePreparation();
    selectedLocation = location;
    _preferredLocationId = location.id;
    _locationSelectionGeneration++;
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

  Future<void> connect() async {
    if (await _explained(_connect)) {
      await _explained(() => _connect(afterGuestRenewal: true));
    }
  }

  bool get _guestSessionNearExpiry =>
      profile?.isGuest == true &&
      _session != null &&
      !identical(_session, _clockAheadSession) &&
      !_session!.expiresAt.isAfter(
        DateTime.now().add(const Duration(minutes: 2)),
      );

  /// The profile refuses the VPN and its address awaits a confirmation, which
  /// happens outside this app: in a browser, on another device.
  bool get _confirmationMayAllowVpn =>
      mayNeedEmailVerification &&
      _personalSession &&
      profile?.canUseVpn == false;

  // Why the last read of the profile failed, if it did.
  ApiFailure? _profileReadFailure;

  /// Reads the profile again before that refusal is repeated, as the
  /// cancellable start of the connection the user asked for. False when it
  /// was cancelled or replaced meanwhile, or when the profile could not be
  /// read: that failure is shown, as nothing tells that a subscription is
  /// missing.
  Future<bool> _rereadProfileForConnection(
    _LocationChangeOperation? locationChange,
  ) async {
    if (isConnecting ||
        isIdentityBusy ||
        isDisconnecting ||
        isStartingLocationMigration ||
        !identical(locationChange, _locationChangeOperation)) {
      return false;
    }
    final bool? read = await _readForConnection((_) => refreshGuestAccount());
    if (read == null) return false;
    final ApiFailure? failure = _profileReadFailure;
    if (read || failure == null) return true;
    _setApiFailureNotice(failure);
    notifyListeners();
    return false;
  }

  /// The choices storage refused at startup are read again before they decide
  /// a tunnel, the same way. Still unread, those shown serve, and the notice
  /// says so. False when it was cancelled or replaced meanwhile.
  Future<bool> _rereadChoicesForConnection() async {
    if (isConnecting ||
        isIdentityBusy ||
        isDisconnecting ||
        isChangingLocation ||
        isStartingLocationMigration) {
      return false;
    }
    return await _readForConnection((owner) async {
          await _rereadUiPreferences(owner: owner);
          return true;
        }) !=
        null;
  }

  /// Runs [read] as work of the connection the user asked for, which that
  /// user can cancel. Null when it was cancelled or replaced meanwhile.
  Future<bool?> _readForConnection(
    Future<bool> Function(Object owner) read,
  ) async {
    final SessionOperation operation = _sessionOperation;
    final int epoch = ++_networkAttemptEpoch;
    final Object owner = _beginConnectionWork();
    _tunnelAttemptOwner = owner;
    // The guest session being renewed would retire this work and what it
    // reads: it waits for the end of [read], as for that of a start.
    final _GuestRenewal? renewal = _guestRenewal;
    renewal?.overtakenBy = owner;
    notifyListeners();
    final bool answer;
    try {
      answer = await read(owner);
      // Received meanwhile, it is adopted now: Cancel stays while it is stored.
      if (renewal != null &&
          _connectionReleased != null &&
          identical(owner, _connectionOwner)) {
        await _joinGuestRenewal(renewal, owner);
      }
    } finally {
      if (identical(owner, _connectionOwner)) {
        _releaseConnectionWork();
        notifyListeners();
      }
    }
    // A guest session renewed meanwhile carries this connection on.
    final bool carriesOn =
        operation.isCurrent ||
        identical(operation.lineage, _sessionOperation.lineage) &&
            await _afterGuestRenewal();
    return _disposed || !carriesOn || epoch != _networkAttemptEpoch
        ? null
        : answer;
  }

  /// The row kept of [location] does not offer [protocol]. The API may offer
  /// it again: nothing else would ever read that list again.
  bool _offerMayBeOutdated(Location? location, VpnProtocol protocol) =>
      location != null &&
      !location.supports(protocol) &&
      isSignedIn &&
      profile?.canUseVpn == true;

  /// Reads the list once more before that refusal is repeated, as
  /// [_rereadProfileForConnection] does. False when it was cancelled or
  /// replaced meanwhile. A list that cannot be read leaves the refusal, which
  /// names the ways out.
  Future<bool> _rereadOfferForConnection(
    _LocationChangeOperation? locationChange,
  ) async {
    if (isConnecting ||
        isIdentityBusy ||
        isDisconnecting ||
        isStartingLocationMigration ||
        !identical(locationChange, _locationChangeOperation)) {
      return false;
    }
    return await _readForConnection((_) async {
          await refreshLocations(quiet: true);
          return true;
        }) !=
        null;
  }

  /// What this controller already knows lets a connection to [location] start;
  /// a refusal is shown, and nothing is asked, stopped or changed.
  bool _connectionAdmitted(Location? location, VpnProtocol protocol) {
    final UserProfile? account = profile;
    if (!isSignedIn || account == null || _session == null) {
      notice = _controllerNotice('vpn_sign_in_required');
      notifyListeners();
      return false;
    }
    if (!account.canUseVpn) {
      if (_profileAwaited) {
        unawaited(_readAwaitedProfile());
        return false;
      }
      // Not const: the same refusal, asked again, is another one to read.
      notice = AppNotice(
        titleKey: 'billing.title',
        messageKey: 'guest.premiumRequired',
      );
      notifyListeners();
      return false;
    }
    if (location == null ||
        !location.supports(protocol) ||
        (protocol == VpnProtocol.amneziaWg &&
            !_amneziaProposableAt(location))) {
      notice = _controllerNotice('protocol_unavailable_at_location');
      notifyListeners();
      return false;
    }
    return true;
  }

  /// Returns true when a guest token rejected during this attempt was renewed
  /// by the attempt itself: the caller may then retry once with the new token.
  Future<bool> _connect({
    _LocationChangeOperation? locationChange,
    bool afterGuestRenewal = false,
  }) => ConnectionTiming.run('connection', () async {
    if ((_guestSessionNearExpiry || _guestRenewal != null) &&
        !await _renewGuestForConnection(allowCache: true)) {
      return false;
    }
    if (_confirmationMayAllowVpn &&
        !await _rereadProfileForConnection(locationChange)) {
      return false;
    }
    // A change of location read them before it chose its protocol.
    if (locationChange == null &&
        _choicesUnread &&
        isSignedIn &&
        !await _rereadChoicesForConnection()) {
      return false;
    }
    if (_offerMayBeOutdated(selectedLocation, _connectionPreference.engine) &&
        !await _rereadOfferForConnection(locationChange)) {
      return false;
    }
    if (_disconnectsInFlight > 0 ||
        isStartingLocationMigration ||
        (isChangingLocation &&
            !identical(locationChange, _locationChangeOperation))) {
      return false;
    }
    if (locationChange != null && !locationChange.isCurrent) return false;
    final SessionOperation operation = _sessionOperation;
    if (!operation.isCurrent) return false;
    if (openVpnRevocation != null) return false;
    var guestRenewed = false;
    var attemptEpoch = -1;
    try {
      final VpnProtocol connectionProtocol = _connectionPreference.engine;
      final amnezia = connectionProtocol == VpnProtocol.amneziaWg;
      if (amnezia && _amneziaKeyRevoked) {
        _noticeAmneziaRenewal();
        return false;
      }
      final UserProfile? activeProfile = profile;
      final _SessionIdentity? activeSession = _identityOf(_session);
      final Location? location = selectedLocation;
      if (!_connectionAdmitted(location, connectionProtocol) ||
          activeProfile == null ||
          activeSession == null ||
          location == null) {
        return false;
      }
      if (isConnecting ||
          isIdentityBusy ||
          tunnelState.phase == VpnRuntimePhase.disconnecting) {
        return false;
      }
      final DeviceLocationMigration? pendingMigration = locationMigration;
      if (pendingMigration != null &&
          pendingMigration.status.isPending &&
          pendingMigration.targetLocationId != location.id) {
        notice = _controllerNotice(
          'location_migration_pending',
          arguments: <String, Object?>{'target': _migrationTargetLabel()},
        );
        notifyListeners();
        return false;
      }

      final Object owner = _beginConnectionWork();
      _tunnelAttemptOwner = owner;
      final networkAttempt = _networkAttempt();
      attemptEpoch = _networkAttemptEpoch;
      if (_guestRenewal case final renewal? when renewal.overtakenBy != null) {
        renewal.overtakenBy = owner;
        networkAttempt.apiSilent = true;
      }
      var silent = false;
      var enrolmentRefused = false;
      _MigrationContext? migrationContext;
      _clearNoticeForAttempt();
      _noticeUnreadChoices(again: true);
      notifyListeners();
      try {
        // The attempt already owns the button, session and command epoch.
        // Cancel or sign-out during a slow renewal must retire this tap too.
        networkAttempt.check();
        if (_profilePreparation != null) {
          await _joinProfilePreparation(networkAttempt, location);
          networkAttempt.check();
        }
        Future<bool>? renewal;
        if (_accessDueForRenewal) {
          renewal = _renewAccessForOperation();
          if (!await _renewalBeforeStart(renewal, networkAttempt, location)) {
            return false;
          }
          networkAttempt.check();
        }
        if (amnezia && _preparedGateway == null) {
          _checkAmneziaRetry(location.id);
        }
        await _prepareTunnelRequest(
          activeProfile.userId,
          check: () {
            operation.check();
            networkAttempt.check();
          },
        );
        await _settleDevicesForConnection(networkAttempt);
        if (_preparedGateway != null &&
            await _connectPrepared(activeProfile, location, networkAttempt)) {
          return false;
        }
        networkAttempt.check();
        // What follows asks the API, with the access still being renewed.
        if (renewal != null) {
          if (!await renewal) return false;
          networkAttempt.check();
        }
        if (amnezia && _preparedGateway != null) {
          _checkAmneziaRetry(location.id);
        }
        await _refreshIpCapability(
          networkAttempt,
          location.id,
          amnezia: amnezia,
        );
        networkAttempt.check();
        _checkProtocolOffered(location.id, connectionProtocol);
        final _LocationPreparation locationPreparation =
            await _prepareLocationForConnection(
              activeProfile: activeProfile,
              session: activeSession,
              location: location,
              protocol: connectionProtocol,
              networkAttempt: networkAttempt,
            );
        operation.check();
        networkAttempt.check();
        if (!locationPreparation.ready) return false;
        migrationContext = locationPreparation.context;
        migrationContext?.check();
        migrationContext?.connectionOwner = owner;

        // A reconnection where the device already is moves nothing: its
        // tunnel protects the traffic until the next one can start
        // ([_stopTunnelInPlace]). Anything else changes what the running
        // tunnel relies on, or was already stopped.
        final bool keepsTunnel =
            (locationChange?.reconnect ?? false) &&
            !locationPreparation.missingDevice;
        if (!keepsTunnel) await _stopActiveTunnelBeforeChange();
        operation.check();
        networkAttempt.check();
        migrationContext?.check();
        final bool permissionGranted = await ConnectionTiming.measure(
          'permission.android',
          _tunnel.requestVpnPermission,
        );
        operation.check();
        networkAttempt.check();
        migrationContext?.check();
        if (!permissionGranted) {
          throw _ControllerFailure(await _vpnPermissionRefusal());
        }
        var replacedRevokedIdentity = false;
        final bool migratedCurrentDevice = locationPreparation.migrated;
        var releasedBlockingOpenVpnProfile = false;
        while (true) {
          try {
            if (amnezia) {
              await _activateAmnezia(
                activeProfile,
                networkAttempt,
                migrationContext,
                missingDevice: locationPreparation.missingDevice,
              );
              operation.check();
              networkAttempt.check();
              migrationContext?.check();
            } else if (connectionProtocol == VpnProtocol.wireGuard) {
              await _connectWireGuard(
                activeProfile,
                location,
                networkAttempt: networkAttempt,
                migrationContext: migrationContext,
                amneziaDevice: locationPreparation.amneziaDevice,
                expectedDeviceId: migratedCurrentDevice
                    ? migrationContext?.deviceId
                    : null,
              );
              operation.check();
              networkAttempt.check();
              migrationContext?.check();
            } else {
              await _connectOpenVpn(
                activeProfile,
                location,
                networkAttempt: networkAttempt,
                migrationContext: migrationContext,
                amneziaDevice: locationPreparation.amneziaDevice,
                expectedDeviceId: migratedCurrentDevice
                    ? migrationContext?.deviceId
                    : null,
                // Without a profile, the move carried no certificate.
                preserveExistingCertificate:
                    migratedCurrentDevice && _activeOpenVpn(currentDevice),
              );
              operation.check();
              networkAttempt.check();
              migrationContext?.check();
            }
            break;
          } on SessionOperationCancelled {
            rethrow;
          } on ApiFailure catch (error) {
            operation.check();
            networkAttempt.check();
            migrationContext?.check();
            if (_refusesLimitedEnrolment(error)) {
              // The local keys may still be those of a device this session
              // has no right to: another key is tried once. Refused as well,
              // the session itself registers no device any more.
              if (replacedRevokedIdentity ||
                  (currentDeviceId == null && !afterGuestRenewal)) {
                enrolmentRefused = true;
                rethrow;
              }
              await _stopTunnelInPlace();
              await _replaceRevokedLocalIdentity(
                activeProfile.userId,
                networkAttempt: networkAttempt,
                migrationContext: migrationContext,
              );
              operation.check();
              networkAttempt.check();
              migrationContext?.check();
              replacedRevokedIdentity = true;
              continue;
            }
            if (amnezia ||
                locationPreparation.amneziaDevice != null ||
                hasAmneziaProfile) {
              // A profile lock is not permission to delete a sibling profile.
              if (amnezia && error.code == 'device_identity_revoked') {
                _amneziaRenewalLineage = operation.lineage;
              }
              rethrow;
            }
            if (!releasedBlockingOpenVpnProfile &&
                error.code == 'device_location_locked' &&
                connectionProtocol == VpnProtocol.wireGuard &&
                currentDeviceId != null) {
              if (_api is AmneziaApiRepository) {
                // A concurrent AmneziaWG attachment can itself explain the
                // lock. Never infer permission to remove OpenVPN from a 409.
                final latest = await _refreshDevicesForConnection(
                  migrationContext: migrationContext,
                  networkAttempt: networkAttempt,
                );
                networkAttempt.check();
                migrationContext?.check();
                final device = _deviceFromSnapshot(latest, currentDeviceId);
                if (device == null ||
                    _hasAmnezia(device) ||
                    hasAmneziaProfile ||
                    !device.profiles.any(
                      (item) =>
                          item.protocol == VpnProtocol.openVpn &&
                          item.status == 'active',
                    )) {
                  rethrow;
                }
              }
              releasedBlockingOpenVpnProfile = true;
              await _stopTunnelInPlace();
              await _releaseOpenVpnForWireGuard(
                activeProfile: activeProfile,
                networkAttempt: networkAttempt,
                migrationContext: migrationContext,
              );
              operation.check();
              networkAttempt.check();
              migrationContext?.check();
              continue;
            }
            if (!replacedRevokedIdentity &&
                error.code == 'device_identity_revoked') {
              // The server has already revoked this identity, so no DELETE is
              // needed or allowed here. Remove the unusable account-scoped
              // material and retry exactly once with fresh native keys.
              await _stopTunnelInPlace();
              if (_amneziaKeyRevoked) {
                // The AmneziaWG key was refused first, and its replacement
                // still waits for the user: only the WireGuard key is renewed.
                if (!await _renewRefusedWireGuard(
                  activeProfile.userId,
                  networkAttempt,
                )) {
                  rethrow;
                }
              } else {
                await _replaceRevokedLocalIdentity(
                  activeProfile.userId,
                  networkAttempt: networkAttempt,
                  migrationContext: migrationContext,
                );
              }
              operation.check();
              networkAttempt.check();
              migrationContext?.check();
              replacedRevokedIdentity = true;
              continue;
            }
            if (replacedRevokedIdentity &&
                error.code == 'device_limit' &&
                !_limitedSession) {
              throw const _ControllerFailure('revoked_identity_device_limit');
            }
            rethrow;
          }
        }
        // Native code emits `connected` only after its own real tunnel proof.
        // The controller deliberately does not claim success here.
      } on _OpenVpnRevocationHandled {
        // Cleanup owns its message; the next connection requires a new user action.
      } on SessionOperationCancelled {
        rethrow;
      } on ApiFailure catch (error) {
        operation.check();
        networkAttempt.check();
        migrationContext?.check();
        guestRenewed = await _handleSessionFailure(
          error,
          operation,
          owner: owner,
          allowGuestRenewal: !afterGuestRenewal,
        );
        operation.check();
        networkAttempt.check();
        migrationContext?.check();
        final Future<NetworkReachability?>? probe = _reachabilityProbe(error);
        final NetworkReachability? reachability = probe == null
            ? null
            : await probe;
        operation.check();
        networkAttempt.check();
        migrationContext?.check();
        void check() {
          operation.check();
          networkAttempt.check();
          migrationContext?.check();
        }

        if (enrolmentRefused) {
          guestRenewed = await _rebindGuestSession(
            error,
            owner: owner,
            allowed: !afterGuestRenewal,
            check: check,
          );
          check();
          return false;
        }
        if (error is _DeviceHeld ||
            _limitedSession &&
                const {
                  'device_limit',
                  'account_login_required',
                }.contains(error.code)) {
          _noticeAccountNeeded(error);
          return false;
        }
        // Started from the cache, or failed with its own notice. Only a
        // WireGuard attempt may start the WireGuard cache.
        try {
          if (_preparedGateway == null &&
              connectionProtocol == VpnProtocol.wireGuard &&
              await _connectCachedWireGuard(
                failure: error,
                reachability: reachability,
                accountId: activeProfile.userId,
                location: location,
                check: check,
              )) {
            return false;
          }
        } on SessionOperationCancelled {
          rethrow;
        } on VpnDisclosureCancelled {
          check();
          _requestsGivenUp++;
          return false;
        } on _ControllerFailure catch (failure) {
          check();
          _publishStartFailure(failure.code, _controllerFailureNotice(failure));
          return false;
        } on NativeVpnException catch (failure) {
          check();
          _publishStartFailure(
            failure.code,
            _nativeNotice(failure.code, protocol: VpnProtocol.wireGuard),
          );
          return false;
        } catch (_) {
          check();
          _publishStartFailure(
            'tunnel_start_failed',
            _controllerNotice(
              'tunnel_start_unexpected',
              diagnosticCode: 'APP-CONNECT · tunnel_start_unexpected',
            ),
          );
          return false;
        }
        final bool suggestStealth =
            !amnezia &&
            reachability == NetworkReachability.online &&
            await _suggestsStealth(error, location.id);
        check();
        if (!_noticeRenewalStorage(error)) {
          _setNotice(
            ApiErrorMessages.fromFailure(
              error,
              reachability: reachability,
              suggestStealth: suggestStealth,
            ),
          );
          if (ApiErrorMessages.networkFailure(error)) _adviseRestart(notice);
        }
        if (amnezia || hasAmneziaProfile) {
          _explainAmneziaFailure(error, amnezia: amnezia, at: location.id);
          if (error.code == 'amneziawg_version_unsupported' ||
              error.code == 'ipv6_unavailable') {
            await refreshLocations(quiet: true);
            check();
          }
        }
        await _refreshAfterCapacityFailure(error, location.id, check: check);
      } on VpnDisclosureCancelled {
        operation.check();
        networkAttempt.check();
        migrationContext?.check();
        // "Not now" leaves the app usable and carries no error notice.
        _requestsGivenUp++;
      } on _ControllerFailure catch (failure) {
        operation.check();
        networkAttempt.check();
        migrationContext?.check();
        _publishStartFailure(failure.code, _controllerFailureNotice(failure));
      } on NativeVpnException catch (error) {
        operation.check();
        networkAttempt.check();
        migrationContext?.check();
        _publishStartFailure(
          error.code,
          _startFailureNotice(error.code, connectionProtocol),
        );
        silent = _noteSilentStart(error.code, location.id);
        // Every stealth candidate failed: the entries are asked once more.
        if (error.code == 'stealth_handshake_timeout') {
          _requestStealthAfterFailure();
        }
      } catch (_) {
        operation.check();
        networkAttempt.check();
        migrationContext?.check();
        _publishStartFailure(
          'tunnel_start_failed',
          _controllerNotice(
            'tunnel_start_unexpected',
            diagnosticCode: 'APP-CONNECT · tunnel_start_unexpected',
          ),
        );
      } finally {
        if (operation.isCurrent && identical(owner, _connectionOwner)) {
          migrationContext?.connectionOwner = null;
          _releaseConnectionWork();
          _syncTunnelMetricsTimer();
          // A list read during this start may have shown why it failed.
          if (silent) _tellDeviceRemoved();
          notifyListeners();
        }
        // Also after a cancellation, whose request may have been applied.
        if (operation.isCurrent && (silent || _deviceDoubt != null)) {
          _prepareProfilesInBackground();
        }
      }
      return false;
    } on SessionOperationCancelled {
      // The renewal retired this attempt's operation; retry once with the new
      // token unless the user cancelled or another attempt started meanwhile.
      return guestRenewed &&
          !afterGuestRenewal &&
          !_disposed &&
          attemptEpoch == _networkAttemptEpoch &&
          (locationChange?.isCurrent ?? true);
    }
  });

  /// A start that failed before native code reported its own state: [shown]
  /// tells it, and the error state says what it left. The last known
  /// protection (lockdown) decides what the error says, and so does the
  /// tunnel it replaces: one not yet stopped still runs.
  void _publishStartFailure(String messageCode, AppNotice shown) {
    final _LocationChangeOperation? change = _locationChangeOperation;
    if (change != null) {
      // Refused before its tunnel was stopped: native code still reports that
      // tunnel, and it still protects the traffic.
      if (change.tunnelInPlace && isTunnelActive) {
        _connectionNotice = notice = shown;
        return;
      }
      // The stop itself already said, with its own code, that it failed.
      if (messageCode == 'tunnel_stop_failed') return;
    }
    _connectionNotice = notice = shown;
    tunnelState = VpnRuntimeState(
      phase: VpnRuntimePhase.error,
      messageCode: messageCode,
      systemProtection: tunnelState.systemProtection,
      noTunnelLeft: _leavesNoTunnel(tunnelState),
      hostWithoutTunnel: _keepsHostWithoutTunnel(tunnelState),
    );
    if (_unansweredStarts.contains(messageCode)) _adviseRestart(shown);
  }

  Future<void> disconnect({
    bool cancelPendingConnection = true,
    bool userRequested = false,
    bool forceNativeStop = false,
  }) => ConnectionTiming.run('disconnect', () async {
    if (cancelPendingConnection) _cancelLocationChange();
    _disconnectsInFlight++;
    try {
      if (cancelPendingConnection) {
        _networkAttemptEpoch++;
        _releaseConnectionWork();
        notifyListeners();
      }
      final SessionOperation operation = _sessionOperation;
      if (!operation.isCurrent) return;
      void check() {
        if (!_sameSession(operation)) throw const SessionOperationCancelled();
      }

      try {
        if (tunnelState.phase == VpnRuntimePhase.idle && !forceNativeStop) {
          return;
        }
        final VpnRuntimeState before = tunnelState;
        final int revision = _tunnelStateRevision;
        final VpnProtocol? stoppingProtocol = before.protocol;
        _locationChangeOperation?.tunnelInPlace = false;
        notice = null;
        tunnelState = VpnRuntimeState(
          phase: VpnRuntimePhase.disconnecting,
          protocol: tunnelState.protocol,
        );
        notifyListeners();
        try {
          final VpnSystemProtectionGateway? systemGateway =
              userRequested && _tunnel is VpnSystemProtectionGateway
              ? _tunnel as VpnSystemProtectionGateway
              : null;
          if (systemGateway == null) {
            await _tunnel.disconnect().timeout(const Duration(seconds: 15));
          } else {
            await systemGateway.disconnectByUser().timeout(
              const Duration(seconds: 15),
            );
          }
          _tunnelStopped = _monotonicNow();
          _renewConnections();
          check();
          if (systemGateway == null) {
            tunnelState = const VpnRuntimeState(phase: VpnRuntimePhase.idle);
          } else {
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
              snapshot = revision == _tunnelStateRevision
                  ? before
                  : tunnelState;
            }
            check();
            tunnelState = snapshot;
          }
        } on TimeoutException {
          check();
          tunnelState = VpnRuntimeState(
            phase: VpnRuntimePhase.error,
            protocol: stoppingProtocol,
            messageCode: 'tunnel_stop_timeout',
          );
          _connectionNotice = notice = _controllerNotice(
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
          );
          _connectionNotice = notice = _controllerNotice(
            'flutter_disconnect_unexpected',
            diagnosticCode: 'APP-STOP · flutter_disconnect_unexpected',
          );
        }
        _syncTunnelMetricsTimer();
        if (!isTunnelActive && isSignedIn) _reloadCatalogueIfMissing();
        notifyListeners();
      } on SessionOperationCancelled {
        return;
      }
    } finally {
      _disconnectsInFlight--;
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

  /// The visible Disconnect control respects Android's system-owned
  /// always-on/lockdown setting. Internal disconnects (server changes,
  /// cleanup, logout) intentionally continue to call [disconnect] directly.
  Future<void> requestUserDisconnect() async {
    // Read before the cancellation below releases this controller's own
    // connection work (see idleShown).
    final bool ownAttempt = canCancelConnectionAttempt;
    // Revoke automatic restart before even waiting for Android's settings read.
    _cancelLocationChange();
    // A stop already under way: its button is disabled from the next frame
    // on, and a tap on the frame still on screen adds nothing to it. Once a
    // stop began, native code no longer holds the VPN established and
    // publishes its permanent VPN as unknown (Android 12+): read here, that
    // second tap opened Android's settings while the first stop was ending.
    if (isDisconnecting || tunnelState.phase == VpnRuntimePhase.disconnecting) {
      return;
    }
    // After a completed end (sign-out, expiry), nothing reopens the scope
    // before an admission or a return to the app: without an account, this
    // stop opens it, or the welcome page's « Se déconnecter » (a VPN host
    // without a tunnel) would do nothing. A session, or an end still under
    // way, keeps its own scope.
    _ensureAnonymousGuestScope();
    final SessionOperation operation = _sessionOperation;
    // Only the stop of a connected tunnel may lead to a review request.
    final bool wasConnected = tunnelState.phase == VpnRuntimePhase.connected;
    // A system restore still waiting has no tunnel the settings could stop,
    // and Android tells nothing true of the permanent VPN before a VPN is
    // established: the app ends that restore itself, so nothing is restored
    // after the user stopped it (native code decides the same).
    final bool systemRestoreWaiting =
        tunnelState.isReconnecting &&
        tunnelState.messageCode == 'system_vpn_restoring';
    // Nor has an error native code published once no tunnel of this app was
    // left: a restore that failed for good keeps its service for Android's
    // permanent VPN, which then reads as unknown. Native code decides that
    // stop: it ends a restore's state in the app, and opens Android's settings
    // itself for anything else the permanent VPN may hold.
    final VpnRuntimePhase phase = tunnelState.phase;
    // Nor has an idle state this controller is not connecting from: a frame
    // still on screen once the IDLE that ended a wait was read. Native code
    // knows whether that IDLE ended a restore (it then stops it in the app)
    // and follows Android's answer otherwise.
    final bool idleShown = phase == VpnRuntimePhase.idle && !ownAttempt;
    // Nor has a connection Android has not established yet (a restore's
    // attempt, a tile's connection): before a VPN is established, native code
    // publishes the permanent VPN its settings tell, not Android's answer for
    // the service, and decides that stop from Android's own answer.
    final bool handshakeShown =
        (phase == VpnRuntimePhase.authorizing ||
            phase == VpnRuntimePhase.preparing ||
            phase == VpnRuntimePhase.connecting) &&
        !tunnelState.isReconnecting;
    // Nor has, for sure, a tunnel native code no longer holds established: an
    // error that may still hold one (an unconfirmed stop keeps its engine,
    // its interface perhaps gone) and a tunnel recovery (OpenVPN's without
    // the interface it keeps, at worst). Native code then publishes the
    // permanent VPN its settings tell, unknown on Android 12+, never Android's
    // answer for the service: read here, that unknown sent the stop to
    // Android's settings even with no permanent VPN. Native code decides from
    // Android's own answer: off, it stops (or tries again) in the app; on, or
    // unknown (Android 8 and 9), it opens the settings itself. For an OpenVPN
    // recovery with no VPN established, where Android answers off knowing
    // nothing, it decides from what the app knows of the permanent VPN (its
    // settings, or Android's answer while that VPN was established).
    final bool tunnelUncertain =
        (phase == VpnRuntimePhase.error && !tunnelState.noTunnelLeft) ||
        (tunnelState.isReconnecting && !systemRestoreWaiting);
    // What is left is decided here: the stop of a connected tunnel, whose
    // flags are Android's own answers for the VPN it established, and of this
    // controller's own connection before native code shows it.
    final bool nativeDecidesStop =
        systemRestoreWaiting ||
        (phase == VpnRuntimePhase.error && tunnelState.noTunnelLeft) ||
        idleShown ||
        handshakeShown ||
        tunnelUncertain;
    if (supportsSystemProtectionSettings) {
      await refreshSystemProtection(notify: false);
      if (!_sameSession(operation)) return;
      final SystemVpnProtection protection = systemProtection;
      if (!nativeDecidesStop && protection.alwaysOn != false) {
        _reviewAfterStopInSettings = wasConnected;
        if (await openSystemVpnSettings()) return;
        // No visit took place: Android's VPN settings cannot open on this
        // device (some Android TV builds have none). The tap did nothing and
        // left the tunnel up (VM campaign of 11/12/2026): the stop is made in
        // the app instead, as without a permanent VPN, and no review waits
        // for a return from those settings. Native code, whose own attempt
        // fails the same way, stops the tunnel in the app too.
        _reviewAfterStopInSettings = false;
        if (!_sameSession(operation)) return;
        // A second tap whose settings failed first already stops it.
        if (isDisconnecting ||
            tunnelState.phase == VpnRuntimePhase.disconnecting) {
          return;
        }
      }
      await disconnect(userRequested: true, forceNativeStop: idleShown);
      if (wasConnected) _afterUserStop();
      return;
    }
    await disconnect();
    if (wasConnected) _afterUserStop();
  }

  /// [check] throws once this connection is no longer wanted, here too.
  Future<void> _prepareTunnelRequest(
    String accountId, {
    required void Function() check,
  }) => ConnectionTiming.measure('prepare.native', () async {
    final VpnSystemProtectionGateway? gateway =
        _tunnel is VpnSystemProtectionGateway
        ? _tunnel as VpnSystemProtectionGateway
        : null;
    if (gateway != null) {
      await _stored(
        () => gateway.prepareTunnelRequest(accountId: accountId),
        check: check,
      );
    }
    check();
  });

  /// Opens Android's VPN settings. False when they could not open, nothing
  /// shown (a device without them, as some Android TV builds are).
  Future<bool> openSystemVpnSettings() async {
    final VpnSystemProtectionGateway? gateway =
        _tunnel is VpnSystemProtectionGateway
        ? _tunnel as VpnSystemProtectionGateway
        : null;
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
    final VpnSystemProtectionGateway? gateway =
        _tunnel is VpnSystemProtectionGateway
        ? _tunnel as VpnSystemProtectionGateway
        : null;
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
    _lifecycleRevision++;
    // Each state decides: hidden -> inactive is the app on screen again.
    _appInBackground = hidden;
    if (!_disposed) _syncTunnelMetricsTimer();
    _billing.onAppPaused();
  }

  Future<void> onAppResumed() async {
    if (_disposed) return;
    final lifecycleRevision = ++_lifecycleRevision;
    _appInBackground = false;
    // The device may have changed network while the app was away.
    _renewConnections();
    _syncTunnelMetricsTimer();
    final resumedOperation = _sessionOperation;
    final authenticationGeneration = _authenticationGeneration;
    final mayResumeGuest = !isAuthenticating;
    await _reconcileTunnelState();
    if (_disposed) return;
    _afterReturnFromVpnSettings();
    if (_unreadUiPreferences.isNotEmpty) {
      await _rereadUiPreferences();
      if (_disposed) return;
      _noticeUnreadChoices();
    }
    if (_guestHomeUnread != null) {
      await _rereadGuestHome();
      if (_disposed) return;
    }
    // Authentication may have started and finished while the snapshot waited.
    // That earlier resume must not revive a credential for another account.
    if (mayResumeGuest &&
        !isAuthenticating &&
        !_storedSessionPending &&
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
    if (_preparedGateway != null && isSignedIn && !_deviceListKnown) {
      unawaited(refreshDevices());
    } else {
      _prepareProfilesInBackground();
    }
    // A newer pause or resume owns Play while the tunnel/profile reads wait.
    if (!_disposed && lifecycleRevision == _lifecycleRevision) {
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
    final revision = _tunnelStateRevision;
    final connectionOwner = _connectionOwner;
    final networkEpoch = _networkAttemptEpoch;
    final generation = ++_tunnelSnapshotGeneration;
    try {
      final state = await _tunnel.getState().timeout(
        const Duration(seconds: 5),
      );
      if (!_disposed &&
          identical(operation, _sessionOperation) &&
          identical(requestedFor, tunnelState) &&
          revision == _tunnelStateRevision &&
          identical(connectionOwner, _connectionOwner) &&
          networkEpoch == _networkAttemptEpoch &&
          generation == _tunnelSnapshotGeneration &&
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
    if ((_guestRenewal != null || _accessDueForRenewal) &&
        !await _renewedForIdentityWork(
          _IdentityMutation(revokesDevice: true),
        )) {
      return false;
    }
    final SessionOperation operation = _sessionOperation;
    if (!operation.isCurrent ||
        !identical(lineage, operation.lineage) ||
        epoch != _deviceEpoch ||
        (amneziaOnly &&
            (!canRevokeAmneziaProfile ||
                currentDeviceId != deviceId ||
                lastProfile != amneziaOnlyProfile))) {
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
      final owner = _IdentityMutation(revokesDevice: true);
      _identityMutation = owner;
      notice = null;
      notifyListeners();
      try {
        final bool revokingCurrent = deviceId == currentDeviceId;
        final _IdentityOperation? target = revokingCurrent
            ? _identityScope(deviceId)
            : null;
        if (revokingCurrent) {
          _cancelProfilePreparation();
          final guarded = amneziaOnly || hasAmneziaProfile;
          await disconnect();
          operation.check();
          target!.check();
          if (guarded && tunnelState.phase != VpnRuntimePhase.idle) {
            return false;
          }
        }
        if (amneziaOnly) {
          _checkAmneziaRetry(currentDevice?.location?.id);
          // The confirmation distinguished a profile-only removal from
          // releasing the last slot. Recheck that distinction at the API.
          final devices = await _refreshDevicesForConnection(
            identityContext: target,
          );
          target!.check();
          final device = _deviceFromSnapshot(devices, deviceId);
          if (!_hasAmnezia(device) ||
              !hasAmneziaProfile ||
              lastProfile != amneziaOnlyProfile ||
              tunnelState.phase != VpnRuntimePhase.idle) {
            return false;
          }
        }
        Future<void> revoke(String access) => amneziaOnly
            ? (_api as AmneziaApiRepository).revokeAmneziaProfile(
                token: access,
                deviceId: deviceId,
              )
            : _api.revokeDevice(token: access, deviceId: deviceId);
        void check() {
          operation.check();
          target?.check();
          if (amneziaOnly &&
              (!hasAmneziaProfile ||
                  lastProfile != amneziaOnlyProfile ||
                  tunnelState.phase != VpnRuntimePhase.idle)) {
            throw const SessionOperationCancelled();
          }
        }

        // The tunnel of this device has just stopped for this request.
        var sent = 0;
        await _resendAfterTunnelStop(() async {
          sent++;
          try {
            await _authorized(
              (access) => revokingCurrent && _tunnel is AmneziaNativeGateway
                  ? _sendAmneziaRevocation(
                      activeProfile.userId,
                      deviceId,
                      () => revoke(access),
                    )
                  : _sendDeviceChange(() => revoke(access)),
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
        if (!amneziaOnly || lastProfile) {
          _removeFromDevices(deviceId);
          notifyListeners();
        }
        if (revokingCurrent) {
          if (amneziaOnly && !lastProfile) {
            _leaveAmneziaRemoved(lineage);
          } else {
            _deviceRemovedIn = lineage;
          }
        }
        if (amneziaOnly && !lastProfile) {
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
        } else if (revokingCurrent) {
          await _stored(
            () => _tunnel.clearAccountIdentity(
              accountId: activeProfile.userId,
              expectedDeviceId: deviceId,
            ),
            check: target!.check,
          );
          operation.check();
          target.check();
          await _sessionWrite(
            operation,
            () => _sessionStore.clearCurrentDeviceId(
              userId: activeProfile.userId,
            ),
            identityContext: target,
          );
          operation.check();
          target.check();
          await _sessionWrite(
            operation,
            () => _sessionStore.clearLocationMigration(
              userId: activeProfile.userId,
              deviceId: deviceId,
            ),
            identityContext: target,
          );
          operation.check();
          target.check();
          currentDeviceId = null;
          if (_claimedElsewhere) _deviceBlockedAt = _deviceEpoch;
          _resetMigration();
        }
        if (revokingCurrent) _amneziaRenewalLineage = null;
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
        if (amneziaOnly && !lastProfile && !_refusedChange(error)) {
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
        if (identical(_identityMutation, owner)) {
          _identityMutation = null;
        }
        if (operation.isCurrent) {
          notifyListeners();
          // The answer was lost: the list tells whether the device is gone.
          if (_deviceDoubt != null) _prepareProfilesInBackground();
        }
      }
    } on SessionOperationCancelled {
      // The renewal retired this operation: revoke once more with its token.
      if (!guestRenewed) return false;
    }
    if (!identical(lineage, _sessionOperation.lineage) ||
        epoch != _deviceEpoch ||
        (amneziaOnly && lastProfile != amneziaOnlyProfile)) {
      return false;
    }
    return _revokeDeviceById(
      deviceId,
      afterGuestRenewal: true,
      amneziaOnly: amneziaOnly,
    );
  }

  Future<void> resetRevokedIdentity() async {
    if (_guestRenewal != null &&
        !await _renewedForIdentityWork(_IdentityMutation())) {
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
    final owner = _IdentityMutation();
    _identityMutation = owner;
    try {
      final UserProfile? activeProfile = profile;
      if (!isSignedIn || activeProfile == null) return;
      final String? deviceId = currentDeviceId;
      final _IdentityOperation target = _identityScope(deviceId);
      await disconnect();
      operation.check();
      target.check();
      try {
        await _stored(
          () => _tunnel.clearAccountIdentity(
            accountId: activeProfile.userId,
            expectedDeviceId: deviceId,
          ),
          check: target.check,
        );
        operation.check();
        target.check();
        await _sessionWrite(
          operation,
          () =>
              _sessionStore.clearCurrentDeviceId(userId: activeProfile.userId),
          identityContext: target,
        );
        operation.check();
        target.check();
        if (deviceId != null) {
          await _sessionWrite(
            operation,
            () => _sessionStore.clearLocationMigration(
              userId: activeProfile.userId,
              deviceId: deviceId,
            ),
            identityContext: target,
          );
          operation.check();
          target.check();
        }
        currentDeviceId = null;
        _resetMigration();
        notice = null;
        if (identical(_identityMutation, owner)) {
          _identityMutation = null;
        }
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
      if (identical(_identityMutation, owner)) {
        _identityMutation = null;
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
    final _IdentityOperation target = _identityScope(deviceId);
    await _stored(
      () => _tunnel.clearAccountIdentity(
        accountId: userId,
        expectedDeviceId: deviceId,
      ),
      check: () {
        target.check();
        networkAttempt.check();
        migrationContext?.check();
      },
    );
    operation.check();
    target.check();
    networkAttempt.check();
    migrationContext?.check();
    await _sessionWrite(
      operation,
      () => _sessionStore.clearCurrentDeviceId(userId: userId),
      migrationContext: migrationContext,
      identityContext: target,
    );
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    if (deviceId != null) {
      await _sessionWrite(
        operation,
        () => _sessionStore.clearLocationMigration(
          userId: userId,
          deviceId: deviceId,
        ),
        migrationContext: migrationContext,
        identityContext: target,
      );
      operation.check();
      networkAttempt.check();
      migrationContext?.check();
      _removeFromDevices(deviceId);
    }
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
        _tunnelAttemptOwner = owner;
        final networkAttempt = _networkAttempt();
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
          operation.check();
          networkAttempt.check();
          context.check();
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
            operation.check();
            networkAttempt.check();
            context.check();
            await _leaveOpenVpnRenewalPending(activeProfile.userId, deviceId);
            operation.check();
            networkAttempt.check();
            context.check();
            rethrow;
          }
          operation.check();
          networkAttempt.check();
          context.check();
          final location = _deviceFromSnapshot(devices, deviceId)?.location;
          if (location == null) {
            throw const _ControllerFailure('openvpn_renewal_unexpected');
          }
          renewalLocationId = location.id;
          await _prepareTunnelRequest(
            activeProfile.userId,
            check: () {
              operation.check();
              networkAttempt.check();
              context.check();
            },
          );
          await _refreshIpCapability(networkAttempt, location.id);
          networkAttempt.check();
          _checkProtocolOffered(location.id, VpnProtocol.openVpn);
          await _stopActiveTunnelBeforeChange();
          operation.check();
          networkAttempt.check();
          context.check();
          final bool permissionGranted = await ConnectionTiming.measure(
            'permission.android',
            _tunnel.requestVpnPermission,
          );
          operation.check();
          networkAttempt.check();
          context.check();
          if (!permissionGranted) {
            throw _ControllerFailure(await _vpnPermissionRefusal());
          }
          final String csr = await _tunnel.getOrCreateOpenVpnCsr(
            accountId: activeProfile.userId,
            deviceId: deviceId,
            renewal: true,
          );
          operation.check();
          networkAttempt.check();
          context.check();
          final (:activation, :renewal) = await _requestOpenVpnActivation(
            context: context,
            accountId: activeProfile.userId,
            deviceId: deviceId,
            csr: csr,
            renewal: true,
            networkAttempt: networkAttempt,
          );
          operation.check();
          networkAttempt.check();
          context.check();
          networkAttempt.check();
          _showIpv4Fallback(networkAttempt, activation.network);
          await _tunnel.connectOpenVpn(
            accountId: activeProfile.userId,
            activation: activation,
            location: location,
            renewal: renewal,
          );
          operation.check();
          networkAttempt.check();
          context.check();
        } on _OpenVpnRevocationHandled {
          // A new connection is explicit, after confirmed cleanup.
        } on SessionOperationCancelled {
          rethrow;
        } on ApiFailure catch (error) {
          context.check();
          operation.check();
          networkAttempt.check();
          context.check();
          await _handleSessionFailure(error, operation, owner: owner);
          operation.check();
          networkAttempt.check();
          context.check();
          _setApiFailureNotice(error);
          if (renewalLocationId == null) return;
          await _refreshAfterCapacityFailure(
            error,
            renewalLocationId,
            check: () {
              operation.check();
              networkAttempt.check();
              context.check();
            },
          );
        } on VpnDisclosureCancelled {
          operation.check();
          networkAttempt.check();
          context.check();
        } on _ControllerFailure catch (failure) {
          context.check();
          operation.check();
          networkAttempt.check();
          context.check();
          notice = _controllerFailureNotice(failure);
        } catch (_) {
          context.check();
          operation.check();
          networkAttempt.check();
          context.check();
          notice = _controllerNotice(
            'openvpn_renewal_unexpected',
            diagnosticCode: 'APP-OVPN-RENEW · renewal_unexpected',
          );
        } finally {
          if (operation.isCurrent && identical(owner, _connectionOwner)) {
            _releaseConnectionWork();
            notifyListeners();
          }
          // A refused renewal leaves its request pending without any tunnel
          // state to announce it.
          unawaited(_refreshOpenVpnCertificate());
        }
      } on SessionOperationCancelled {
        return;
      }
    },
  );

  /// A renewal asked for while the API cannot be reached, with no tunnel to
  /// keep: native code prepares the request and keeps it pending, so the
  /// next connection renews the certificate, from the application, the tile
  /// or Android, as the options then announce. That connection checks the
  /// device's location itself. A live tunnel is left alone: preparing a
  /// request needs its identity free.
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

  Future<void> _signOut({Object? authenticationOwner}) async {
    // Local logout cannot depend on provider availability. Invalidate pending
    // Google admission immediately; private recovery tickets remain if offline.
    final googleCancellation = _googleAuth.hasPendingIntent
        ? _googleAuth.cancel()
        : Future<bool>.value(true);
    final String? oldToken = token ?? _withheldSession?.accessToken;
    final Future<bool>? nativeLogout = _beginNativeLogout();
    final Future<void> ending = _terminateSession(
      authenticationOwner: authenticationOwner,
    );
    unawaited(googleCancellation.then<void>((_) {}, onError: (Object _) {}));
    unawaited(_googleAuth.clearCredentialState());
    if (oldToken != null || nativeLogout != null) {
      unawaited(_logoutRemotely(oldToken, nativeLogout: nativeLogout));
    }
    await ending;
    await googleCancellation;
  }

  /// The session is logged out by native code, which writes the logout
  /// durably (the refresh token of a renewable session, which must still be
  /// stored, otherwise the access: always for guests and restricted Play
  /// sessions, never converted) before the end below clears the session
  /// (_clearNativeSession waits for its answer), then sends it until the
  /// server answers. A stored session this process could not read has neither
  /// account nor access here: native code then reads the active one.
  Future<bool>? _beginNativeLogout() {
    final SessionRenewalStore? store = _renewalStore;
    final UserProfile? owner = profile;
    final AuthSession? session = _session ?? _withheldSession;
    if (store == null || (session == null && !_storedSessionUnreadable)) {
      return null;
    }
    final Future<bool> logout = store.logoutSession(
      userId: owner?.userId,
      accessToken: session?.accessToken,
    );
    _pendingNativeLogout = logout.then<void>(
      (_) {},
      onError: (Object _, StackTrace _) {},
    );
    return logout;
  }

  /// Ends on the server a session it opened and this app never took: refused
  /// by storage, or left by the user meanwhile. Nobody else holds its token.
  void _logoutUnlessAdopted(AuthSession? received) {
    if (received != null && !_identityOf(received)!.adopted) {
      unawaited(_logoutRemotely(received.accessToken));
    }
  }

  Future<void> _logoutRemotely(
    String? oldToken, {
    Future<bool>? nativeLogout,
  }) async {
    try {
      // Written durably by native code, which sends it until answered.
      if (nativeLogout != null && await nativeLogout) return;
    } catch (_) {
      // Without that answer the access-token logout below still applies.
    }
    if (oldToken == null) return;
    for (var sent = 0; ; sent++) {
      try {
        return await _resendPassingRefusal(
          () => _api.logout(oldToken).timeout(const Duration(seconds: 20)),
          check: () {
            if (_disposed) throw const SessionOperationCancelled();
          },
          harmless: true,
        );
      } on ApiNetworkException {
        // Nobody asks for it later: the session would stay open to its end.
        if (sent == _resendPauses.length || _disposed) return;
        await _migrationDelay(_resendPauses[sent]);
      } catch (_) {
        // Remote logout must never restore or modify a locally ended session.
        return;
      }
    }
  }

  /// A retry keeps the causes of the end it completes or joins.
  Future<void> retrySessionTermination() =>
      _terminateSession(abandoned: _sessionAbandoned, retry: true);

  /// Ends the session for one of three causes. A voluntary end (the default)
  /// revokes automatic guest recovery. An expiry keeps it and shows the expiry
  /// notice. An abandoned automatic admission only erases what it may have
  /// committed: recovery, its message and any Retry-After delay are kept.
  /// Requests joining one end are merged, in Dart as in native storage.
  Future<void> _terminateSession({
    bool expired = false,
    bool abandoned = false,
    bool retry = false,
    Object? authenticationOwner,
  }) {
    if (authenticationOwner == null ||
        !_ownsAuthentication(authenticationOwner)) {
      _authenticationOwner = null;
    }
    _sessionExpired = _sessionExpired || expired;
    if (_terminationTask != null) {
      // A voluntary request joining any end still revokes recovery. A retry
      // is never one: it only completes the end it joins.
      if (!retry && !abandoned && !expired) {
        _forgetGuestRecovery();
        _terminationVoluntary = true;
      }
      _sessionAbandoned = _sessionAbandoned && abandoned;
      _joinNativeEnd();
      return _terminationTask!;
    }
    _sessionAbandoned = abandoned;
    if (!retry) _terminationVoluntary = !abandoned && !expired;
    // The voluntary end sent below revokes guest recovery itself, with the
    // session purge: no registered intent still waits for its opt-out.
    if (_terminationVoluntary) _guestRecoveryBlocked = false;
    _sentEndCauses.clear();
    _clockAheadSession = null;
    // A renewal still waiting on a native write cannot own the next scope; the
    // native end fences its late write (C1-02).
    _guestRenewal = null;
    _terminationGeneration++;
    final Completer<void> done = Completer<void>();
    _terminationTask = done.future;
    _sessionOperation.invalidate();
    _invalidateGuestResume();
    _guestActionOwner = null;
    _guestAccessRead = null;
    _claimedIdentity = null;
    _guestHomeUserId = null;
    _guestHomeUnread = null;
    if (!abandoned) _forgetGuestRecovery();
    _storedSessionUnreadable = false;
    _withheldSession = null;
    _registeredSession = null;
    _endOfflineStart();
    _cancelLocationChange();
    _locationChangeOperation = null;
    _invalidateListRefreshes();
    _identityMutation = null;
    _releaseConnectionWork();
    _completedRevocations.clear();
    _forgetRevocation();
    _amneziaRenewalLineage = null;
    _amneziaRetry = null;
    _session = null;
    _accountRestorationOwner = null;
    _storedSessionReader = null;
    _pendingVerificationNeeded = null;
    profile = null;
    currentDeviceId = null;
    _resetMigration();
    _cancelProfilePreparation();
    _deviceListKnown = false;
    _deviceDoubt = null;
    deviceListMayBeOutdated = false;
    _deviceReread = null;
    _silentStarts = null;
    _removedAmneziaAt.clear();
    _deviceRemovedIn = null;
    _deviceBlockedAt = null;
    deviceList = const DeviceList(limit: 2, devices: <VpnDevice>[]);
    mayNeedEmailVerification = false;
    isInitializing = false;
    isLoadingDevices = false;
    _tunnelMetricsTimer?.cancel();
    _tunnelMetricsTimer = null;
    tunnelState = VpnRuntimeState(
      phase: VpnRuntimePhase.disconnecting,
      protocol: tunnelState.protocol,
      messageCode: 'session_ending',
    );
    notice = null;
    sessionTermination = SessionTerminationResult(
      tunnelStopped: false,
      sessionCleared: false,
      inProgress: true,
      sessionExpired: _sessionExpired,
    );
    notifyListeners();
    unawaited(_finishSessionTermination(done));
    return done.future;
  }

  Future<void> _finishSessionTermination(Completer<void> done) async {
    try {
      // Drain submitted writes, but never wait for pending API requests. A
      // stuck write cannot hold the end: native storage fences it by itself,
      // and later writes start a new queue instead of waiting behind it.
      var drained = true;
      await _sessionWrites.timeout(
        _sessionWriteDrainLimit,
        onTimeout: () {
          drained = false;
        },
      );
      if (!drained) _sessionWrites = Future<void>.value();
      final Future<SessionTerminationResult> clearing = _clearNativeSession();
      final SessionTerminationResult result;
      try {
        result = await clearing.timeout(_sessionClearLimit);
      } on TimeoutException {
        if (_disposed) return;
        // Unconfirmed, not in progress: the cleanup page offers a retry, and a
        // late native answer still completes this end if nothing replaced it.
        sessionTermination = const SessionTerminationResult(
          tunnelStopped: false,
          sessionCleared: false,
          stopError: 'session_termination_unconfirmed',
        );
        final int generation = _terminationGeneration;
        unawaited(
          clearing.then<void>((late) {
            if (!_disposed &&
                _terminationTask == null &&
                generation == _terminationGeneration &&
                sessionTermination != null) {
              _applySessionTermination(late);
              notifyListeners();
            }
          }, onError: (Object _) {}),
        );
        return;
      }
      if (_disposed) return;
      _applySessionTermination(result);
    } catch (_) {
      if (!_disposed) {
        sessionTermination = const SessionTerminationResult(
          tunnelStopped: false,
          sessionCleared: false,
          stopError: 'session_termination_unconfirmed',
          storageError: 'secure_storage_write_failed',
        );
      }
    } finally {
      _terminationTask = null;
      done.complete();
      if (!_disposed) notifyListeners();
    }
  }

  List<SessionEndCause> get _requiredEndCauses => <SessionEndCause>[
    if (_sessionExpired) SessionEndCause.expired,
    if (_terminationVoluntary) SessionEndCause.voluntary,
    if (!_sessionExpired && !_terminationVoluntary) SessionEndCause.abandoned,
  ];

  /// Sends every cause of this end at once: native storage merges requests
  /// that join one end. A store without causes gets the legacy flag once.
  Future<SessionTerminationResult> _clearNativeSession() async {
    // Never before native code has answered a logout: it reads and writes
    // down the refresh token that this end erases. It waits for neither the
    // server nor the tunnel mutex. A late answer still completes the end.
    final Future<void>? logout = _pendingNativeLogout;
    if (logout != null) {
      await logout;
      if (identical(_pendingNativeLogout, logout)) _pendingNativeLogout = null;
    }
    final int generation = _terminationGeneration;
    return _storedInSteps(
      _sendSessionEnd,
      refusal: (answer) => answer.sessionCleared ? null : answer.storageError,
      check: () {
        if (_disposed || generation != _terminationGeneration) {
          throw const SessionOperationCancelled();
        }
      },
    );
  }

  Future<SessionTerminationResult> _sendSessionEnd() async {
    final SecureSessionStore store = _sessionStore;
    final List<SessionEndCause> causes = _requiredEndCauses;
    _sentEndCauses.addAll(causes);
    if (store is! SessionEndCauseStore) {
      return store.clearSession(expired: _sessionExpired || _sessionAbandoned);
    }
    final List<SessionTerminationResult> results =
        await Future.wait(<Future<SessionTerminationResult>>[
          for (final SessionEndCause cause in causes)
            (store as SessionEndCauseStore).clearSessionFor(cause),
        ]);
    return results.last;
  }

  /// A cause added once the end was sent joins the same native end.
  void _joinNativeEnd() {
    final SecureSessionStore store = _sessionStore;
    if (_sentEndCauses.isEmpty || store is! SessionEndCauseStore) return;
    for (final SessionEndCause cause in _requiredEndCauses) {
      if (_sentEndCauses.add(cause)) {
        unawaited(
          (store as SessionEndCauseStore)
              .clearSessionFor(cause)
              .then<void>((_) {}, onError: (Object _) {}),
        );
      }
    }
  }

  void _forgetGuestRecovery() {
    _guestMessage = null;
    _guestRecoveryMessage = null;
    _guestRecoveryNotice = null;
    _guestRecoveryDeferral = null;
    _guestRetryDelay?.timer.cancel();
    _guestRetryDelay = null;
    _guestRenewalDelay?.timer.cancel();
    _guestRenewalDelay = null;
  }

  void _applySessionTermination(SessionTerminationResult result) {
    sessionTermination = result.isComplete ? null : result;
    tunnelState = VpnRuntimeState(
      phase: result.tunnelStopped
          ? VpnRuntimePhase.idle
          : VpnRuntimePhase.error,
      protocol: result.tunnelStopped ? null : tunnelState.protocol,
      messageCode: result.stopError,
    );
    if (result.isComplete && _sessionExpired) {
      _showSessionExpiredNotice();
    }
  }

  void clearNotice() {
    notice = null;
    notifyListeners();
  }

  /// A new attempt replaces the previous notice, except the clock notice: it
  /// says what the next launch will decide (C4-04).
  void _clearNoticeForAttempt() {
    if (notice?.arguments['code'] != 'device_clock_ahead') notice = null;
  }

  Future<void> _handleInitialSessionWriteFailure(
    NativeVpnException error,
  ) async {
    // A failed commit may have left native session material behind. Reuse the
    // confirmed stop/erase transition before admitting another login.
    await _terminateSession();
    if (!_disposed && sessionTermination == null && _session == null) {
      notice = _nativeNotice(error.code);
      notifyListeners();
    }
  }

  Future<bool> _setSession(
    AuthSession session, {
    required bool verificationNeeded,
    bool Function()? authorizationCurrent,
  }) async {
    final SessionOperation operation = _sessionOperation;
    operation.check();
    void checkAuthorization() {
      if (authorizationCurrent?.call() == false) {
        throw const SessionOperationCancelled();
      }
    }

    checkAuthorization();
    _withdrawAutomaticDiagnostics();
    // An explicit sign-in revokes automatic guest recovery before its session
    // is written: an older guest can never replace this account later, even
    // if its first restoration fails and it expires before succeeding.
    _guestRecoveryDeferral = null;
    final guestStore = _guestStore;
    if (guestStore != null) {
      try {
        await _sessionWrite(operation, () {
          checkAuthorization();
          return guestStore.writeGuestAutoResume(false);
        });
      } on NativeVpnException {
        // Restoration repeats this durable opt-out before publishing the
        // account, and stays pending (with a retry) until it succeeds.
      }
      operation.check();
      checkAuthorization();
    }
    await _sessionWrite(operation, () {
      checkAuthorization();
      return _sessionStore.writeSession(session);
    });
    operation.check();
    checkAuthorization();
    // No automatic recovery is left to explain.
    _forgetGuestRecoveryFailure();
    _issuedSession = session;
    _registeredSession = session;
    _storedSessionUnreadable = false;
    _withheldSession = null;
    _session = session;
    _pendingVerificationNeeded = verificationNeeded;
    return _restoreAccount(
      verificationNeeded: verificationNeeded,
      notify: false,
      authorizationCurrent: authorizationCurrent,
    );
  }

  Future<void> retryAccountRestoration() async {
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
    if (_offlineStart case final _OfflineStart start) {
      _withdrawOfflineTarget(start);
    }
    try {
      final bool sessionUnread = _storedSessionUnreadable;
      if (sessionUnread || _unreadUiPreferences.isNotEmpty) {
        final SessionOperation operation = _sessionOperation;
        final Object reader = _storedSessionReader = Object();
        notifyListeners();
        try {
          // First: the restored account prepares the location chosen.
          await _rereadUiPreferences();
          operation.check();
          if (sessionUnread) await _restoreStoredSession(operation);
        } finally {
          // A session end freed it, and another retry may own it since.
          if (identical(_storedSessionReader, reader)) {
            _storedSessionReader = null;
          }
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

  Future<bool> _restoreAccount({
    bool? verificationNeeded,
    bool notify = true,
    String? expectedUserId,
    bool Function()? authorizationCurrent,
  }) async {
    final SessionOperation operation = _sessionOperation;
    operation.check();
    final AuthSession? expiring = _session;
    if (expiring == null || _accountRestorationOwner != null) return false;
    final Object owner = Object();
    if (!_sessionLive(expiring)) {
      // The renewal is part of the restoration: up to its whole wait on a
      // silent network, the retry shows it and is not sent twice.
      _accountRestorationOwner = owner;
      if (notify) notifyListeners();
      _offerAfterSilence();
      bool renewed = false;
      try {
        renewed = await _renewExpiredAccess(expiring, operation);
      } finally {
        if (identical(_accountRestorationOwner, owner)) {
          _accountRestorationOwner = null;
          if (!renewed && operation.isCurrent && notify) notifyListeners();
        }
      }
      // Its guest may have been resumed, and restored, in its place.
      if (!renewed) return isSignedIn;
    }
    // The same session, with the access native code may have renewed.
    final AuthSession? session = _session;
    if (session == null || _accountRestorationOwner != null) return false;
    final _SessionIdentity identity = _identityOf(session)!;
    final int deviceEpoch = _deviceEpoch;
    _accountRestorationOwner = owner;
    _cancelProfilePreparation();
    profile = null;
    _resetMigration();
    if (notify) notifyListeners();
    void check() {
      operation.check();
      if (!identical(_accountRestorationOwner, owner) ||
          authorizationCurrent?.call() == false ||
          !identical(_identityOf(_session), identity) ||
          _deviceEpoch != deviceEpoch) {
        throw const SessionOperationCancelled();
      }
    }

    bool published = false;
    try {
      final UserProfile restoredProfile = await _restoreProfileOrFindTunnel(
        check,
      );
      check();
      if (expectedUserId != null && restoredProfile.userId != expectedUserId) {
        throw const NativeVpnException('invalid_arguments');
      }
      final guestStore = _guestStore;
      if (guestStore != null &&
          !restoredProfile.isGuest &&
          !restoredProfile.profileRedacted &&
          restoredProfile.canManageAccount) {
        await _sessionWrite(operation, () {
          check();
          return guestStore.writeGuestAutoResume(false);
        });
        check();
      }
      // A renewable session is already bound to its account and native code
      // owns its stored access: writing an older one would end its renewal.
      if (identity.renewal != _AccessRenewal.renewable) {
        await _sessionWrite(operation, () {
          check();
          return _sessionStore.writeSession(
            session,
            userId: restoredProfile.userId,
          );
        });
        check();
      }
      Future<String?> readRestoredDevice() async {
        try {
          return await _sessionStore.readCurrentDeviceId(
            userId: restoredProfile.userId,
          );
        } on NativeVpnException catch (error) {
          if (error.code != 'secure_storage_corrupt') rethrow;
          check();
          // Its Keystore key is gone for good: the device binding is forgotten
          // and a new device is registered at the next connection (P6).
          await _sessionWrite(operation, () {
            check();
            return _sessionStore.clearCurrentDeviceId(
              userId: restoredProfile.userId,
            );
          });
          return null;
        }
      }

      final String? restoredDevice = await readRestoredDevice();
      check();
      final OpenVpnRevocationResult? revocation = restoredDevice == null
          ? null
          : await _tunnel.getOpenVpnRevocation(
              accountId: restoredProfile.userId,
              deviceId: restoredDevice,
            );
      check();
      if (revocation != null &&
          (revocation.accountId != restoredProfile.userId ||
              revocation.deviceId != restoredDevice)) {
        throw const NativeVpnException('invalid_arguments');
      }
      // The account's own profile says whether its address is confirmed
      // (absent: unknown). An e-mail sign-in has no answer of its own: an
      // unconfirmed address was never shown after it (23/11/2026).
      final bool profileUnconfirmed = _unconfirmedAddress(restoredProfile);
      final bool reminderRequested =
          profileUnconfirmed ||
          (verificationNeeded ??
              ((await _safe<bool?>(
                    _preferences.readVerificationNeeded(
                      userId: restoredProfile.userId,
                    ),
                  )) ??
                  false));
      check();
      // The address may have been confirmed outside this app since the last
      // launch. Only an unknown status can still need the old reminder.
      final bool restoredVerification =
          reminderRequested && !restoredProfile.hasVerifiedEmail;
      if (verificationNeeded != null ||
          profileUnconfirmed ||
          reminderRequested != restoredVerification) {
        // A local hint must prevent neither a sign-in nor a user's return.
        // A later restoration writes it again if this write failed.
        await _safe<void>(
          _sessionWrite(operation, () {
            check();
            return _preferences.writeVerificationNeeded(
              userId: restoredProfile.userId,
              value: restoredVerification,
            );
          }),
        );
        check();
      }
      DeviceList restoredDevices = const DeviceList(limit: 2, devices: []);
      var listed = false;
      final int devicesGeneration = ++_devicesRefreshGeneration;
      isLoadingDevices = true;
      final doubt = _settleableDoubt;
      try {
        restoredDevices = await _resendPassingRefusal(
          () => _authorized(_api.listDevices, check: check),
          check: check,
          harmless: true,
        );
        check();
        listed = true;
      } on ApiFailure catch (error) {
        check();
        // As a profile refused below: its guest resumes, or the session ends.
        if (error.code == 'unauthorized' || error.statusCode == 401) rethrow;
        // Device metadata can be refreshed later; secure admission below is
        // still required before publishing a usable account.
        if (devicesGeneration == _devicesRefreshGeneration) {
          _setApiFailureNotice(error);
        }
      } finally {
        if (operation.isCurrent &&
            devicesGeneration == _devicesRefreshGeneration) {
          isLoadingDevices = false;
        }
      }
      DeviceLocationMigration? migration;
      if (restoredDevice != null) {
        try {
          migration = await _sessionStore.readLocationMigration(
            userId: restoredProfile.userId,
            deviceId: restoredDevice,
          );
          check();
          if (migration != null && migration.deviceId != restoredDevice) {
            throw const CorruptLocationMigration();
          }
          // A ready POST may have been stored just before process death.
          // The device list just read can complete its final check even if
          // the selected protocol is no longer offered at the destination.
          if (migration != null &&
              migration.status == LocationMigrationStatus.ready &&
              devicesGeneration == _devicesRefreshGeneration &&
              _confirmsMigration(restoredDevices, migration)) {
            try {
              await _sessionWrite(operation, () {
                check();
                return _sessionStore.clearLocationMigration(
                  userId: restoredProfile.userId,
                  deviceId: restoredDevice,
                );
              });
              check();
              migration = null;
            } on NativeVpnException catch (error) {
              // Keep the record and its retry action without denying sign-in.
              check();
              notice = _nativeNotice(error.code);
            }
          }
        } on CorruptLocationMigration {
          check();
          await _sessionWrite(operation, () {
            check();
            return _sessionStore.clearLocationMigration(
              userId: restoredProfile.userId,
              deviceId: restoredDevice,
            );
          });
          check();
          migration = null;
        }
      }
      check();
      final previouslyActivated =
          restoredProfile.isGuest &&
          await _readGuestHome(restoredProfile.userId);
      check();
      // Publish one coherent account only after secure binding and all local
      // admission records have been read. The pending page keeps VPN controls.
      profile = restoredProfile;
      if (previouslyActivated) _guestHomeUserId = restoredProfile.userId;
      currentDeviceId = restoredDevice;
      if (devicesGeneration == _devicesRefreshGeneration) {
        if (listed) {
          _publishDevices(restoredDevices, doubt);
        } else {
          deviceList = restoredDevices;
          _deviceListKnown = false;
          deviceListMayBeOutdated = true;
        }
      }
      mayNeedEmailVerification = restoredVerification;
      _pendingVerificationNeeded = null;
      if (restoredDevice != null) {
        _revocationOperation = _identityScope(restoredDevice);
        _revocationResult =
            revocation?.isComplete == true || revocation?.stale == true
            ? null
            : revocation;
      }
      final _MigrationContext context = _migrationScope();
      context.value = migration;
      // Followed on its own only while no tunnel runs. A tunnel
      // running meanwhile (the quick tile, for one, replays its last proven
      // profile without reading the migration) is never stopped unasked:
      // the card and its resume button stay, and that explicit follow
      // ([resumeLocationMigration]) stops it. Once that tunnel no longer
      // runs, the follow starts by itself ([_followMigrationHeldByTunnel]).
      if (migration?.status.isPending == true &&
          !isConnecting &&
          !isIdentityBusy) {
        if (_leavesNoTunnel(tunnelState)) {
          unawaited(_followLocationMigration(context, refreshFirst: false));
        } else {
          _holdMigrationFollow(context);
        }
      }
      _noticeClockAhead(session);
      _tellDeviceRemoved();
      // Every account publication ends here: a catalogue missed before it
      // (offline start, failed reload) is loaded now, in the background.
      _reloadCatalogueIfMissing();
      unawaited(_refreshOpenVpnCertificate());
      _scheduleSessionUpgrade();
      _renewGuestAhead();
      published = true;
      return true;
    } on ApiFailure catch (error) {
      check();
      // The session refused, with the latest access it was given.
      final AuthSession refused = _session!;
      final bool unauthorized =
          error.statusCode == 401 || error.code == 'unauthorized';
      final bool registered =
          unauthorized &&
          expectedUserId == null &&
          identical(refused, _registeredSession);
      final bool? guestRecovery =
          !registered &&
              expectedUserId == null &&
              !_guestResuming &&
              unauthorized &&
              _guestStore != null
          ? await _readGuestAutoResume()
          : false;
      if (registered) {
        // A refused registered session never resumes the guest behind it. If
        // recovery cannot be revoked now, it stays pending with a notice.
        if (!await _confirmGuestOptOut(operation)) return false;
        check();
      } else if (guestRecovery == null) {
        // A transient read decides nothing: the session and its tunnel are
        // kept and the restoration stays pending with a retry (P5).
        check();
        notice = _nativeNotice('secure_storage_read_failed');
        return false;
      } else if (guestRecovery) {
        operation.check();
        // The cached token may have been revoked before its local expiry.
        // Release restoration ownership before reentering it with the same
        // durable guest credential and native device binding.
        _accountRestorationOwner = null;
        final _GuestRecovery recovery = await _resumeGuestSession(
          operation,
          previous: refused,
        );
        if (_guestRecoveryRefused(recovery, operation, refused)) {
          await _terminateSession(expired: true);
        }
        return recovery == _GuestRecovery.admitted;
      }
      await _handleSessionFailure(error, operation);
      check();
      // A start tried meanwhile has just said why it failed.
      if (connectionFailure == null ||
          !ApiErrorMessages.networkFailure(error)) {
        _setApiFailureNotice(error);
      }
      return false;
    } on NativeVpnException catch (error) {
      check();
      notice = _nativeNotice(error.code);
      return false;
    } finally {
      if (identical(_accountRestorationOwner, owner)) {
        _accountRestorationOwner = null;
        // Every admitted session (startup, sign-in, registration, Google,
        // guest) reads whether Stealth is offered, once it is signed in.
        if (published) {
          // The read that led here ends too: this work needs the account.
          _storedSessionReader = null;
          _refreshStealthInBackground();
          _prepareProfilesInBackground();
        }
        // Startup tells its own end, unless its page gave way already.
        if (operation.isCurrent &&
            (notify || (isInitializing && !_startupHeld))) {
          notifyListeners();
        }
      }
    }
  }

  Future<DeviceLocationMigration?> _readLocationMigration(
    _MigrationContext context,
  ) async {
    context.check();
    final String? deviceId = context.deviceId;
    if (deviceId == null) return null;
    try {
      final DeviceLocationMigration? saved = await _sessionStore
          .readLocationMigration(userId: context.userId, deviceId: deviceId);
      context.check();
      if (saved != null && saved.deviceId != deviceId) {
        throw const CorruptLocationMigration();
      }
      return saved;
    } on CorruptLocationMigration {
      context.check();
      await _clearStoredMigration(context);
      context.check();
      return null;
    } catch (_) {
      context.check();
      rethrow;
    }
  }

  Future<void> _followLocationMigration(
    _MigrationContext context, {
    required bool refreshFirst,
  }) async {
    Object? owner;
    try {
      context.check();
      final DeviceLocationMigration? saved = context.value;
      if (saved == null || isConnecting || isIdentityBusy) return;
      // Asked for or started here, this follow replaces the one a running
      // tunnel held ([_followMigrationHeldByTunnel]).
      _heldMigrationFollow = null;
      owner = _migrationFollowOwner = _beginConnectionWork();
      context.connectionOwner = owner;
      notice = null;
      notifyListeners();
      try {
        // A ready record only needs the device list. The migration endpoint
        // may have retired it already and no running tunnel needs to stop.
        final ready = saved.status == LocationMigrationStatus.ready;
        if (!ready) {
          // An unconfirmed stop may have left its tunnel running: asked again.
          await _stopActiveTunnelBeforeChange(
            uncertain: !_leavesNoTunnel(tunnelState),
          );
          context.check();
        }
        final DeviceLocationMigration current = refreshFirst && !ready
            ? await _pollLocationMigration(context, saved)
            : saved;
        context.check();
        await _waitForLocationMigration(context, current);
        context.check();
      } on SessionOperationCancelled {
        rethrow;
      } on ApiFailure catch (error) {
        context.check();
        await _handleSessionFailure(error, context.session, owner: owner);
        context.check();
        // Without an answer, nothing is known of the migration: its follow
        // starts again by itself, on the return to the app at the latest.
        if (error is ApiNetworkException) _holdMigrationFollow(context);
        _setApiFailureNotice(error);
        await _refreshAfterCapacityFailure(
          error,
          saved.targetLocationId,
          check: context.check,
        );
      } on _ControllerFailure catch (failure) {
        context.check();
        notice = _controllerFailureNotice(failure);
      } on NativeVpnException catch (error) {
        context.check();
        notice = _nativeNotice(error.code);
      } catch (_) {
        context.check();
        notice = _controllerFailureNotice(
          const _ControllerFailure('location_migration_verification_failed'),
        );
      }
    } on SessionOperationCancelled {
      // The replacing account/device owns the UI and further requests.
    } finally {
      if (owner != null &&
          context.isCurrent &&
          identical(owner, _connectionOwner)) {
        _releaseConnectionWork();
        context.connectionOwner = null;
        if (context.value == null) _tellDeviceRemoved();
        _syncTunnelMetricsTimer();
        notifyListeners();
      }
    }
  }

  /// Holds the follow of [context]'s pending migration while a tunnel runs,
  /// or after a request the network lost ([_followMigrationHeldByTunnel]).
  void _holdMigrationFollow(_MigrationContext context) {
    final DeviceLocationMigration? migration = context.value;
    if (migration == null) return;
    _heldMigrationFollow = (
      context: context,
      migrationId: migration.migrationId,
    );
  }

  /// The follow of a pending migration that the account's restoration or a
  /// guest renewal held while a tunnel ran (B1) starts by itself, once, as
  /// soon as no tunnel of this app is known to be left ([_leavesNoTunnel], as
  /// for that hold): that tunnel failed (the quick tile's attempt the app was
  /// opened during, for one), or a stop or a cancellation ended it. A stop
  /// refused or not confirmed proves nothing: its tunnel may still run, and
  /// its own notice stays. Left alone, the
  /// migration kept the main button inert. Work under way (a connection, an
  /// identity change, a stop) keeps it held until the next tunnel state or
  /// the end of a stop. It is dropped once its account, device or session
  /// changed, or its migration is no longer the one held, still pending; a
  /// follow asked for ([resumeLocationMigration]) replaces it. A running
  /// tunnel is still never stopped unasked.
  void _followMigrationHeldByTunnel() {
    final held = _heldMigrationFollow;
    if (held == null) return;
    final _MigrationContext context = held.context;
    final DeviceLocationMigration? migration = context.value;
    if (!context.isCurrent ||
        migration == null ||
        migration.migrationId != held.migrationId ||
        !migration.status.isPending) {
      _heldMigrationFollow = null;
      return;
    }
    if (!_leavesNoTunnel(tunnelState) ||
        isStartingLocationMigration ||
        isConnecting ||
        isChangingLocation ||
        isIdentityBusy ||
        isDisconnecting) {
      return;
    }
    _heldMigrationFollow = null;
    unawaited(_followLocationMigration(context, refreshFirst: true));
  }

  Future<_LocationPreparation> _prepareLocationForConnection({
    required UserProfile activeProfile,
    required _SessionIdentity session,
    required Location location,
    required VpnProtocol protocol,
    required IpActivationAttempt networkAttempt,
  }) => ConnectionTiming.measure('prepare.location', () async {
    final _MigrationContext context = _migrationScope();
    context.check();
    if (context.userId != activeProfile.userId ||
        !identical(context.identity, session)) {
      throw const SessionOperationCancelled();
    }
    context.connectionOwner = _connectionOwner;
    try {
      final DeviceList snapshot = await _refreshDevicesForConnection(
        migrationContext: context,
        networkAttempt: networkAttempt,
      );
      context.check();
      if (context.deviceId == null) return const _LocationPreparation.ready();
      VpnDevice? device = _deviceFromSnapshot(snapshot, context.deviceId);
      // Known here, that delay refuses the connection before its tunnel is
      // stopped or its device moved; [_connectOpenVpn] reads it again.
      if (device != null && protocol == VpnProtocol.openVpn) {
        await _checkOpenVpnRequestDelay(activeProfile.userId, device.deviceId);
        context.check();
        networkAttempt.check();
      }
      if (device != null &&
          _hasAmnezia(device) &&
          device.location?.id != location.id &&
          _api is AmneziaApiRepository &&
          _tunnel is AmneziaNativeGateway) {
        // Its list of devices never read before, this connection goes to the
        // location that took the place of the chosen one: refused, the chosen
        // one is selected again ([_selectTiedLocation]).
        if (device.location?.id == _preferredLocationId) {
          throw const _ControllerFailure('protocol_unavailable_at_location');
        }
        // The device moves: its AmneziaWG profile, which the API keeps at
        // its node, is released first, without asking the user for it.
        if (!await _releaseAmneziaForMove(
          context,
          activeProfile,
          device,
          networkAttempt,
        )) {
          return const _LocationPreparation.ready();
        }
        final DeviceList released = await _refreshDevicesForConnection(
          migrationContext: context,
          networkAttempt: networkAttempt,
        );
        context.check();
        device = _deviceFromSnapshot(released, context.deviceId);
      }
      final amneziaDevice = _hasAmnezia(device) ? device : null;
      DeviceLocationMigration? saved =
          context.value ?? await _readLocationMigration(context);
      context.check();
      context.value = saved;
      if (saved != null && device == null) {
        // Removed elsewhere, this device has nothing left to move: this
        // connection registers it again.
        await _clearStoredMigration(context);
        saved = null;
      }
      if (saved != null) {
        _validateMigration(context, saved);
        if (saved.targetLocationId != location.id &&
            saved.status != LocationMigrationStatus.ready) {
          throw _ControllerFailure(
            'location_migration_pending',
            arguments: <String, Object?>{'target': _migrationTargetLabel()},
          );
        }
        if (saved.targetLocationId == location.id) {
          // Once ready, only the device list is read: a failure there stops
          // nothing.
          if (saved.status != LocationMigrationStatus.ready) {
            await _stopActiveTunnelBeforeChange();
            context.check();
          }
          final DeviceLocationMigration current =
              saved.status == LocationMigrationStatus.blocked
              ? await _pollLocationMigration(context, saved)
              : saved;
          context.check();
          final bool ready = await _waitForLocationMigration(context, current);
          context.check();
          return _LocationPreparation(
            ready: ready,
            migrated: ready,
            context: ready ? context : null,
            amneziaDevice: amneziaDevice,
          );
        }
      }
      if (device == null ||
          device.location == null ||
          device.location!.id == location.id) {
        return _LocationPreparation.ready(
          // Existing profiles are attached idempotently by device ID. This
          // includes a WG-only device when resuming an incomplete prefetch.
          amneziaDevice:
              _preparedGateway != null &&
                  _api is AmneziaApiRepository &&
                  device?.location?.id == location.id
              ? device
              : amneziaDevice,
          missingDevice: device == null,
        );
      }
      // WireGuard keeps its direct device registration contract.
      if (protocol == VpnProtocol.wireGuard) {
        return const _LocationPreparation.ready();
      }
      final mayReregister = _mayReregisterAt(location, device, protocol);
      if (!mayReregister ||
          (_servesMigrations(device.location!.id) &&
              _servesMigrations(location.id))) {
        try {
          final bool ready = await _migrateCurrentDeviceTo(
            context,
            location,
            saved,
            networkAttempt,
          );
          context.check();
          return _LocationPreparation(
            ready: ready,
            migrated: ready,
            context: ready ? context : null,
          );
        } on ApiFailure catch (error) {
          context.check();
          if (!mayReregister ||
              !await _needsNewOpenVpnProfile(error, context)) {
            rethrow;
          }
          context.check();
        }
      }
      await _reregisterDeviceAt(
        location,
        activeProfile: activeProfile,
        device: device,
        protocol: protocol,
        context: context,
        networkAttempt: networkAttempt,
      );
      return const _LocationPreparation.ready();
    } catch (error) {
      context.check();
      // As for a follow the network interrupted ([_followLocationMigration]).
      if (error is ApiNetworkException) _holdMigrationFollow(context);
      rethrow;
    } finally {
      if (context.isCurrent) context.connectionOwner = null;
    }
  });

  /// The API moves a device it finds by its WireGuard key to a destination
  /// that is ready, whatever became of the server it leaves; a key it does not
  /// know would make a second device.
  bool _mayReregisterAt(
    Location location,
    VpnDevice device,
    VpnProtocol protocol,
  ) =>
      _activeWireGuard(device) &&
      !_hasAmnezia(device) &&
      locations.any(
        (item) => item.id == location.id && item.supports(protocol),
      );

  /// Whether the server at [locationId] can take part in a migration, which
  /// needs OpenVPN at both ends and first waits for the one the device
  /// leaves: without any limit, and nothing else can change meanwhile. The
  /// catalogue drops within seconds a server that is down or in maintenance.
  /// One this app itself hides, as full, still answers.
  bool _servesMigrations(String locationId) =>
      _capacityRejectedLocations.containsKey(locationId) ||
      locations.any(
        (item) => item.id == locationId && item.supports(VpnProtocol.openVpn),
      );

  /// Whether [error] refuses a migration, before anything was written, for a
  /// reason that ends with a new OpenVPN profile: the server left is not
  /// ready, the certificate is about to end, or its authority is not that of
  /// the destination.
  Future<bool> _needsNewOpenVpnProfile(
    ApiFailure error,
    _MigrationContext context,
  ) async {
    switch ((error.statusCode, error.code)) {
      case (503, 'target_unavailable') || (409, 'target_ca_mismatch'):
        return true;
      case (409, 'location_migration_blocked'):
        // Also the answer for a migration the server itself has blocked: only
        // the certificate kept here tells them apart. The API asks for five
        // minutes of validity; the clock of the phone may differ.
        final certificate = await _tunnel.getOpenVpnCertificateStatus(
          accountId: context.userId,
          deviceId: context.deviceId!,
        );
        return !(certificate.notAfter?.isAfter(
              DateTime.now().add(const Duration(hours: 1)),
            ) ??
            false);
      default:
        return false;
    }
  }

  /// Moves this device to [location] without a migration, as the API allows
  /// ([_mayReregisterAt]): its OpenVPN profile, which holds it where it is, is
  /// revoked, and the same WireGuard key is registered at the destination.
  /// The connection then makes a new profile there. Interrupted at any step,
  /// the device is still this one, and the next connection goes on from there.
  Future<void> _reregisterDeviceAt(
    Location location, {
    required UserProfile activeProfile,
    required VpnDevice device,
    required VpnProtocol protocol,
    required _MigrationContext context,
    required IpActivationAttempt networkAttempt,
  }) async {
    await _stopActiveTunnelBeforeChange();
    context.check();
    networkAttempt.check();
    // Only the record of a move already over is left here.
    if (context.value != null) await _clearStoredMigration(context);
    // Without a profile left, the API confirms its revocation all the same:
    // an attempt interrupted after it may have kept the revoked keys here.
    if (protocol == VpnProtocol.openVpn || _activeOpenVpn(device)) {
      await _releaseOpenVpnForWireGuard(
        activeProfile: activeProfile,
        networkAttempt: networkAttempt,
        migrationContext: context,
      );
    }
    // OpenVPN registers its device itself ([_connectOpenVpn]); AmneziaWG
    // attaches its profile where the device already is.
    if (protocol == VpnProtocol.amneziaWg) {
      await _ensureLogicalDevice(
        activeProfile: activeProfile,
        location: location,
        networkAttempt: networkAttempt,
        amneziaDevice: null,
      );
    }
  }

  /// The contexts given are those of the command that needs the list: once
  /// one of them ends, the request is not sent (again).
  Future<DeviceList> _refreshDevicesForConnection({
    _MigrationContext? migrationContext,
    _IdentityOperation? identityContext,
    IpActivationAttempt? networkAttempt,
  }) async {
    final SessionOperation operation = _sessionOperation;
    operation.check();
    migrationContext?.check();
    final int generation = ++_devicesRefreshGeneration;
    isLoadingDevices = true;
    notifyListeners();
    final doubt = _settleableDoubt;
    void check() {
      operation.check();
      migrationContext?.check();
      identityContext?.check();
      networkAttempt?.check();
    }

    try {
      final DeviceList received = await _resendAfterTunnelStop(
        () => _authorized(_api.listDevices, check: check),
        check: check,
        directRead: true,
      );
      operation.check();
      migrationContext?.check();
      if (generation == _devicesRefreshGeneration) {
        _publishDevices(received, doubt);
      }
      // Connection admission uses its own checked snapshot; a newer UI refresh
      // may own publication without changing this operation's input mid-flight.
      return received;
    } on ApiFailure {
      if (!_disposed &&
          operation.isCurrent &&
          generation == _devicesRefreshGeneration) {
        deviceListMayBeOutdated = true;
      }
      rethrow;
    } finally {
      if (!_disposed &&
          operation.isCurrent &&
          generation == _devicesRefreshGeneration) {
        isLoadingDevices = false;
        notifyListeners();
      }
    }
  }

  VpnDevice? _deviceFromSnapshot(DeviceList snapshot, String? deviceId) =>
      snapshot.devices.cast<VpnDevice?>().firstWhere(
        (device) => device?.deviceId == deviceId,
        orElse: () => null,
      );

  bool _confirmsMigration(
    DeviceList snapshot,
    DeviceLocationMigration record,
  ) =>
      _deviceFromSnapshot(snapshot, record.deviceId)?.location?.id ==
      record.targetLocationId;

  Future<bool> _migrateCurrentDeviceTo(
    _MigrationContext context,
    Location location,
    DeviceLocationMigration? saved,
    IpActivationAttempt networkAttempt,
  ) async {
    context.check();
    final String? deviceId = context.deviceId;
    if (deviceId == null) return true;
    await _stopActiveTunnelBeforeChange();
    context.check();
    if (saved != null && saved.targetLocationId != location.id) {
      if (saved.status != LocationMigrationStatus.ready) {
        throw _ControllerFailure(
          'location_migration_pending',
          arguments: <String, Object?>{'target': _migrationTargetLabel()},
        );
      }
      await _clearStoredMigration(context);
      context.check();
    }
    final DeviceLocationMigration migration;
    bool recordStored = false;
    if (saved != null && saved.targetLocationId == location.id) {
      migration = saved;
    } else {
      void check() {
        context.check();
        networkAttempt.check();
      }

      // The first request after the stop of a tunnel. Asked again, a move
      // already accepted is given back as it is.
      migration = await _resendAfterTunnelStop(() async {
        // The POST can be accepted after the local connection is cancelled.
        // Keep its account/device ownership separate from the continuation.
        _migrationStartRequest = context;
        notifyListeners();
        try {
          final DeviceLocationMigration accepted = await _authorized(
            (access) => _sendDeviceMove(
              location,
              () => _api.startLocationMigration(
                token: access,
                deviceId: deviceId,
                locationId: location.id,
              ),
              check: context.check,
            ),
            check: context.check,
          );
          await _retainAcceptedMigration(context, accepted, location.id);
          return accepted;
        } finally {
          if (identical(_migrationStartRequest, context)) {
            _migrationStartRequest = null;
            notifyListeners();
          }
        }
      }, check: check);
      recordStored = true;
    }
    context.check();
    _validateMigration(context, migration, targetLocationId: location.id);
    return _waitForLocationMigration(
      context,
      migration,
      recordStored: recordStored,
    );
  }

  /// Executes the documented transition for a logical device whose OpenVPN
  /// profile locks its location: to WireGuard, or to a new OpenVPN profile
  /// ([_reregisterDeviceAt]). Server revocation is completed first;
  /// only then is the matching local OpenVPN identity removed. The WireGuard
  /// key, logical device id and account session are deliberately untouched.
  Future<void> _releaseOpenVpnForWireGuard({
    required UserProfile activeProfile,
    required IpActivationAttempt networkAttempt,
    _MigrationContext? migrationContext,
  }) async {
    final SessionOperation operation = _sessionOperation;
    operation.check();
    migrationContext?.check();
    final String? deviceId = currentDeviceId;
    if (deviceId == null) {
      throw const _ControllerFailure('invalid_device');
    }
    // The answer can come after the user cancelled and connected again: the
    // cleanup names the keys as they are now, not those used by then.
    final int identityUse = await _tunnel.getOpenVpnIdentityUse();
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    void check() {
      operation.check();
      networkAttempt.check();
      migrationContext?.check();
    }

    await _resendAfterTunnelStop(
      () => _authorized(
        (access) =>
            _api.revokeOpenVpnProfile(token: access, deviceId: deviceId),
        check: check,
      ),
      check: check,
    );
    operation.check();
    // A cancellation does not keep the keys the API has just revoked.
    migrationContext?.checkAccount();
    await _stored(
      () => _tunnel.clearOpenVpnIdentity(
        accountId: activeProfile.userId,
        deviceId: deviceId,
        identityUse: identityUse,
      ),
      check: () {
        operation.check();
        migrationContext?.checkAccount();
      },
    );
    operation.check();
    migrationContext?.check();
  }

  void _validateMigration(
    _MigrationContext context,
    DeviceLocationMigration value, {
    DeviceLocationMigration? expected,
    String? targetLocationId,
    bool checkContinuation = true,
  }) {
    if (checkContinuation) {
      context.check();
    } else {
      context.checkAccount();
    }
    if (context.deviceId == null ||
        value.deviceId != context.deviceId ||
        (targetLocationId != null &&
            value.targetLocationId != targetLocationId) ||
        (expected != null &&
            (value.migrationId != expected.migrationId ||
                value.targetLocationId != expected.targetLocationId ||
                value.sourceLocationId != expected.sourceLocationId))) {
      throw const _ControllerFailure('location_migration_conflict');
    }
  }

  Future<void> _retainAcceptedMigration(
    _MigrationContext context,
    DeviceLocationMigration migration,
    String targetLocationId,
  ) async {
    _validateMigration(
      context,
      migration,
      targetLocationId: targetLocationId,
      checkContinuation: false,
    );
    // Publish before writing so a storage failure still leaves a resumable
    // record in this session. Rebinding never revives the cancelled owner.
    final record = context.isCurrent ? context : _migrationScope();
    record.value = migration;
    notifyListeners();
    await _sessionWrite(context.session, () {
      context.checkAccount();
      return _sessionStore.writeLocationMigration(
        userId: context.userId,
        migration: migration,
      );
    });
    context.checkAccount();
  }

  Future<DeviceLocationMigration> _pollLocationMigration(
    _MigrationContext context,
    DeviceLocationMigration previous,
  ) async {
    _validateMigration(context, previous);
    final DeviceLocationMigration received;
    try {
      // It can be the first request after the stop of a tunnel.
      received = await _resendAfterTunnelStop(
        () => _authorized(
          (access) => _api.getLocationMigration(
            token: access,
            deviceId: previous.deviceId,
            migrationId: previous.migrationId,
          ),
          check: context.check,
        ),
        check: context.check,
        directRead: true,
      );
    } on ApiFailure catch (error) {
      context.check();
      if (error.statusCode != 404) rethrow;
      return _settleForgottenMigration(context, previous);
    }
    context.check();
    _validateMigration(context, received, expected: previous);
    return received;
  }

  /// The API no longer knows [previous]: asking again gets the same answer,
  /// and the record kept the location and the protocol locked. The device
  /// list, never trusted alone for a pending migration, now tells how it
  /// ended. A list that cannot be read keeps the record.
  Future<DeviceLocationMigration> _settleForgottenMigration(
    _MigrationContext context,
    DeviceLocationMigration previous,
  ) async {
    final DeviceList snapshot = await _refreshDevicesForConnection(
      migrationContext: context,
    );
    context.check();
    if (_confirmsMigration(snapshot, previous)) {
      return DeviceLocationMigration(
        migrationId: previous.migrationId,
        deviceId: previous.deviceId,
        sourceLocationId: previous.sourceLocationId,
        targetLocationId: previous.targetLocationId,
        status: LocationMigrationStatus.ready,
      );
    }
    await _clearStoredMigration(context);
    throw const _ControllerFailure('location_migration_verification_failed');
  }

  Future<void> _clearStoredMigration(_MigrationContext context) async {
    context.check();
    final String? deviceId = context.deviceId;
    if (deviceId == null) return;
    try {
      await _sessionWrite(context.session, () {
        context.check();
        return _sessionStore.clearLocationMigration(
          userId: context.userId,
          deviceId: deviceId,
        );
      });
    } catch (_) {
      context.check();
      rethrow;
    }
    context.check();
    context.value = null;
  }

  /// [recordStored]: [migration] was just written successfully (the accepted
  /// POST), so its first pending cycle need not write it again.
  Future<bool> _waitForLocationMigration(
    _MigrationContext context,
    DeviceLocationMigration migration, {
    bool recordStored = false,
  }) => ConnectionTiming.measure('migration.total', () async {
    _validateMigration(context, migration);
    DeviceLocationMigration current = migration;
    // The record this loop knows to be stored. A poll that repeats it is not
    // written again: each write is an encrypted record and a full-file commit.
    Map<String, Object?>? written = recordStored
        ? migration.toStorageJson()
        : null;
    int unhintedWaits = 0;
    for (int attempt = 0; ; attempt++) {
      context.check();
      if (current.status == LocationMigrationStatus.activating ||
          current.status == LocationMigrationStatus.ready) {
        _noteLocationChangeActivation();
      }
      if (current.status == LocationMigrationStatus.blocked) {
        if (_deviceGone) {
          // Removed elsewhere: the API blocks its migration for good.
          await _clearStoredMigration(context);
          return false;
        }
        await _storeLocationMigration(context, current);
        context.check();
        notice = _controllerNotice('location_migration_blocked');
        notifyListeners();
        return false;
      }
      if (current.status == LocationMigrationStatus.ready) {
        // Kept before it is verified: after a failed read of the devices, or
        // the end of the process, its follow only reads them again
        // ([_followLocationMigration]). The API may have retired its address,
        // and nothing is left to stop. A failed write changes nothing for
        // this session, which holds it in memory: the check goes on.
        if (!identical(context.value, current)) {
          context.value = current;
          await _safe<void>(_storeLocationMigration(context, current));
          context.check();
        }
        final DeviceList snapshot = await _refreshDevicesForConnection(
          migrationContext: context,
        );
        context.check();
        if (!_confirmsMigration(snapshot, current)) {
          if (_deviceFromSnapshot(snapshot, current.deviceId) == null) {
            // Removed elsewhere, it has nothing left to move.
            await _clearStoredMigration(context);
          }
          throw const _ControllerFailure(
            'location_migration_verification_failed',
          );
        }
        // A follow can finish without a new registration. The old
        // location no longer describes the device's WireGuard endpoint.
        if (_stealth?.target?.locationId != current.targetLocationId) {
          _stealth?.target = null;
        }
        await _clearStoredMigration(context);
        context.check();
        notifyListeners();
        return true;
      }
      if (attempt >= _migrationMaxPollAttempts) break;
      final Map<String, Object?> record = current.toStorageJson();
      if (written != null && mapEquals(written, record)) {
        _validateMigration(context, current);
        context.value = current;
      } else {
        await _storeLocationMigration(context, current);
        written = record;
      }
      context.check();
      notifyListeners();
      // A server hint is always honoured. Without one, check again after
      // 0.5 s and 1 s before settling on 2 s, so a migration that finishes
      // quickly does not hold the change for whole periods.
      final int? hint = current.retryAfterSeconds;
      final Duration wait = hint != null
          ? Duration(seconds: hint)
          : switch (unhintedWaits++) {
              0 => const Duration(milliseconds: 500),
              1 => const Duration(seconds: 1),
              _ => const Duration(seconds: 2),
            };
      await ConnectionTiming.measure(
        'migration.retry_wait',
        () => context.wait(_migrationDelay(wait)),
      );
      context.check();
      current = await _pollLocationMigration(context, current);
      context.check();
    }
    await _storeLocationMigration(context, current);
    context.check();
    notice = _controllerNotice(
      'location_migration_slow',
      arguments: <String, Object?>{
        'target': _migrationTargetLabel(current.targetLocationId),
      },
    );
    notifyListeners();
    return false;
  });

  Future<void> _storeLocationMigration(
    _MigrationContext context,
    DeviceLocationMigration migration,
  ) async {
    _validateMigration(context, migration);
    await _sessionWrite(context.session, () {
      _validateMigration(context, migration);
      return _sessionStore.writeLocationMigration(
        userId: context.userId,
        migration: migration,
      );
    });
    context.check();
    context.value = migration;
  }

  Future<void> _connectWireGuard(
    UserProfile activeProfile,
    Location location, {
    required IpActivationAttempt networkAttempt,
    required VpnDevice? amneziaDevice,
    String? expectedDeviceId,
    _MigrationContext? migrationContext,
  }) => ConnectionTiming.measure('wireguard.prepare_connect', () async {
    final SessionOperation operation = _sessionOperation;
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    final String publicKey = await _tunnel.getOrCreateWireGuardPublicKey(
      accountId: activeProfile.userId,
    );
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    final registration = await _wireGuardConfiguration(
      networkAttempt,
      amneziaDevice,
      publicKey,
      location,
    );
    final configuration = registration.configuration;
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    if (expectedDeviceId != null &&
        configuration.deviceId != expectedDeviceId) {
      throw const _ControllerFailure('location_migration_device_changed');
    }
    final _StealthTarget target = await _rememberDevice(
      activeProfile.userId,
      configuration,
      location,
      publicKey: registration.publicKey,
      networkAttempt: networkAttempt,
      migrationContext: migrationContext,
    );
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    _settleVerificationReminder(operation);
    _showIpv4Fallback(networkAttempt, configuration.network);
    void check() {
      operation.check();
      networkAttempt.check();
      migrationContext?.check();
    }

    // A fresh device or a completed move supersedes old prepared profiles.
    // Finish the secondary preparations here too, before native routing.
    final prepared = _preparedGateway;
    if (prepared != null) {
      _prepareProfilesInBackground(afterRegistration: true);
      await _joinProfilePreparation(networkAttempt, location);
      check();
      if (_connectionPreference == ProtocolPreference.stealth) {
        await _stealthTransport(target: target, check: check);
        check();
      }
      await _stopTunnelInPlace();
      check();
      await prepared.connectPreparedProfile(
        accountId: activeProfile.userId,
        deviceId: target.deviceId,
        locationId: location.id,
        preference: _connectionPreference,
      );
      check();
      return;
    }
    final transport = await _stealthTransport(target: target, check: check);
    check();
    await _stopTunnelInPlace();
    check();
    if (transport == null) {
      await _tunnel.connectWireGuard(
        accountId: activeProfile.userId,
        configuration: configuration,
        location: location,
      );
    } else {
      // A refusal of native code (stealth_entries_unavailable included)
      // ends the attempt: nothing is started in its place.
      await _stealthGateway!.connectWireGuardTransport(
        accountId: activeProfile.userId,
        configuration: configuration,
        location: location,
        transport: transport,
      );
    }
    check();
  });

  Future<void> _connectOpenVpn(
    UserProfile activeProfile,
    Location location, {
    required IpActivationAttempt networkAttempt,
    required VpnDevice? amneziaDevice,
    String? expectedDeviceId,
    _MigrationContext? migrationContext,
    bool preserveExistingCertificate = false,
  }) => ConnectionTiming.measure('openvpn.prepare_connect', () async {
    final SessionOperation operation = _sessionOperation;
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    final String deviceId = await _ensureLogicalDevice(
      activeProfile: activeProfile,
      location: location,
      networkAttempt: networkAttempt,
      amneziaDevice: amneziaDevice,
      expectedDeviceId: expectedDeviceId,
      migrationContext: migrationContext,
    );
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    final context = _identityScope(
      deviceId,
      migrationContext: migrationContext,
    );
    try {
      final OpenVpnCertificateStatus certificateStatus = await _tunnel
          .getOpenVpnCertificateStatus(
            accountId: activeProfile.userId,
            deviceId: deviceId,
          );
      operation.check();
      networkAttempt.check();
      migrationContext?.check();
      context.check();
      networkAttempt.check();
      if (certificateStatus.retryAfterSeconds case final int wait) {
        throw _openVpnRequestsHeld(wait);
      }
      // Native code refuses a CSR while the engine that uses its key runs:
      // the certificate request is the one that waits for the stop.
      await _stopTunnelInPlace();
      operation.check();
      networkAttempt.check();
      migrationContext?.check();
      context.check();
      final String csr = await _tunnel.getOrCreateOpenVpnCsr(
        accountId: activeProfile.userId,
        deviceId: deviceId,
        renewal: certificateStatus.requiresRenewal,
      );
      operation.check();
      networkAttempt.check();
      migrationContext?.check();
      context.check();
      final (:activation, :renewal) = await _requestOpenVpnActivation(
        context: context,
        accountId: activeProfile.userId,
        deviceId: deviceId,
        csr: csr,
        renewal: certificateStatus.requiresRenewal,
        networkAttempt: networkAttempt,
      );
      operation.check();
      networkAttempt.check();
      migrationContext?.check();
      context.check();
      networkAttempt.check();
      _showIpv4Fallback(networkAttempt, activation.network);
      _settleVerificationReminder(operation);
      await _tunnel.connectOpenVpn(
        accountId: activeProfile.userId,
        activation: activation,
        location: location,
        preserveExistingCertificate: preserveExistingCertificate,
        renewal: renewal,
      );
      operation.check();
      networkAttempt.check();
      migrationContext?.check();
      context.check();
    } catch (_) {
      context.check();
      rethrow;
    }
  });

  Future<String> _ensureLogicalDevice({
    required UserProfile activeProfile,
    required Location location,
    required IpActivationAttempt networkAttempt,
    required VpnDevice? amneziaDevice,
    String? expectedDeviceId,
    _MigrationContext? migrationContext,
  }) => ConnectionTiming.measure('device.ensure', () async {
    final SessionOperation operation = _sessionOperation;
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    final String publicKey = await _tunnel.getOrCreateWireGuardPublicKey(
      accountId: activeProfile.userId,
    );
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    final registration = await _wireGuardConfiguration(
      networkAttempt,
      amneziaDevice,
      publicKey,
      location,
    );
    final configuration = registration.configuration;
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    if (expectedDeviceId != null &&
        configuration.deviceId != expectedDeviceId) {
      throw const _ControllerFailure('location_migration_device_changed');
    }
    await _rememberDevice(
      activeProfile.userId,
      configuration,
      location,
      publicKey: registration.publicKey,
      networkAttempt: networkAttempt,
      migrationContext: migrationContext,
    );
    operation.check();
    networkAttempt.check();
    migrationContext?.check();
    return configuration.deviceId;
  });

  Future<_StealthTarget> _rememberDevice(
    String userId,
    DeviceConfiguration configuration,
    Location location, {
    required String publicKey,
    required IpActivationAttempt networkAttempt,
    _MigrationContext? migrationContext,
  }) async {
    final SessionOperation operation = _sessionOperation;
    operation.check();
    migrationContext?.check();
    networkAttempt.check();
    // Both protocols register the logical device. A new endpoint
    // supersedes any previous target, including for requests in flight.
    final _StealthTarget target = (
      accountId: userId,
      deviceId: configuration.deviceId,
      locationId: location.id,
      destination: configuration.endpoint,
    );
    _stealthStateForSession()?.target = target;
    final String? replaced = currentDeviceId;
    currentDeviceId = target.deviceId;
    networkAttempt.deviceId = currentDeviceId;
    networkAttempt.deviceEpoch = _deviceEpoch;
    await _sessionWrite(operation, () {
      networkAttempt.check();
      return _sessionStore.writeCurrentDeviceId(
        userId: userId,
        deviceId: target.deviceId,
      );
    }, migrationContext: migrationContext);
    // The AmneziaWG key of a replaced device leaves with it.
    if (replaced != null && replaced != target.deviceId) {
      _amneziaRenewalLineage = null;
    }
    operation.check();
    migrationContext?.check();
    networkAttempt.check();
    final gateway = _preparedGateway;
    if (gateway != null && location.supports(VpnProtocol.wireGuard)) {
      _deviceRemovedIn = null;
      final profiles = currentDevice?.profiles ?? const <VpnProfile>[];
      _updateProfiles(target.deviceId, location, [
        for (final item in profiles)
          if (item.protocol != VpnProtocol.wireGuard) item,
        const VpnProfile(protocol: VpnProtocol.wireGuard, status: 'active'),
      ]);
      await _sessionWrite(
        operation,
        () => gateway.cacheWireGuardProfile(
          accountId: userId,
          configuration: configuration,
          location: location,
          publicKey: publicKey,
        ),
        migrationContext: migrationContext,
        networkAttempt: networkAttempt,
      );
      networkAttempt.check();
      migrationContext?.check();
    }
    return target;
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
    _tunnelStateRevision++;
    final VpnRuntimeState? attemptBase = _attemptBaseState;
    if (attemptBase != null && !_sameRuntimeStep(attemptBase, state)) {
      _attemptStateMoved = true;
    }
    _recordDiagnosticState(state);
    final cleanup = state.openVpnRevocation;
    if (cleanup != null &&
        cleanup.accountId == profile?.userId &&
        cleanup.deviceId == currentDeviceId &&
        !_completedRevocations.contains(_revocationKey(cleanup))) {
      if (cleanup.isComplete || cleanup.stale) {
        _completedRevocations.add(_revocationKey(cleanup));
        _revocationResult = null;
      } else {
        _revocationOperation = _identityScope(cleanup.deviceId);
        _revocationResult = cleanup;
      }
    }
    final SessionTerminationResult? ending = state.sessionTermination;
    // Only an end still in progress carries its cause. A completed expiry
    // must not turn a later voluntary logout into an expiry. During its own
    // end, Dart already knows the causes it asked for: an older bridge that
    // publishes its legacy flag cannot turn an abandoned end into an expiry.
    if (ending != null && !ending.isComplete) {
      if (_terminationTask == null) {
        _sessionExpired = _sessionExpired || ending.sessionExpired;
      }
      sessionTermination = ending;
    } else if (ending != null &&
        _terminationTask == null &&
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
      _onExclusionsSkipped();
    } else if (proven) {
      // A start that failed before it may have forgotten some, and only a
      // connected tunnel names them.
      unawaited(_rereadExcludedApps());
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
    _noteTunnelForReview(tunnelState, state);
    // Also for a stop asked outside the application.
    if (!_leavesNoTunnel(tunnelState) && _leavesNoTunnel(state)) {
      _tunnelStopped = _monotonicNow();
    }
    tunnelState = state;
    _tunnelSamples.value = state;
    _syncTunnelMetricsTimer();
    _noticeNativeError(state);
    // An active tunnel hid a missing catalogue; a stopped one would show it.
    if (!isTunnelActive && isSignedIn) _reloadCatalogueIfMissing();
    // A connection, also one native code made alone, may have renewed it.
    if (!countersOnly &&
        (state.phase == VpnRuntimePhase.connected ||
            state.phase == VpnRuntimePhase.idle ||
            state.phase == VpnRuntimePhase.error)) {
      unawaited(_refreshOpenVpnCertificate());
    }
    // Entries past their refresh date are asked again, through the tunnel.
    if (proven) {
      _silentStarts = null;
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
    final String? shownCode = _shownNativeError;
    if (_shownErrorIsRecoveryIssue && shownCode != null && issue != shownCode) {
      // The same recovery, waiting for a network or trying again: its notice,
      // dismissed or not, is not set a second time.
      if (_shownIssueIsOfRestore
          ? state.phase == VpnRuntimePhase.preparing ||
                state.phase == VpnRuntimePhase.connecting
          : state.isReconnecting && !state.isSystemRestore) {
        return;
      }
      final AppNotice? shown = notice;
      if (shown != null &&
          shown.titleKey == 'notice.native.title' &&
          shown.arguments['code'] == _nativeLocalizationCode(shownCode)) {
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
    if (code == _shownNativeError) return;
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
    _shownNativeError = code;
    _shownErrorIsRecoveryIssue = issue != null;
    _shownIssueIsOfRestore = state.isSystemRestore;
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
    // While nothing is on screen, a steady WireGuard tunnel needs no sample
    // (the resume reconciles its state). OpenVPN keeps it: the sample is one
    // of the paths that detect its failures. A recovery keeps it too.
    final bool hiddenSteadyWireGuard =
        _appInBackground &&
        tunnelState.phase == VpnRuntimePhase.connected &&
        (tunnelState.protocol == VpnProtocol.wireGuard ||
            tunnelState.protocol == VpnProtocol.amneziaWg);
    if (hiddenSteadyWireGuard ||
        (tunnelState.phase != VpnRuntimePhase.connected &&
            !tunnelState.isWireGuardRecovery)) {
      _tunnelMetricsTimer?.cancel();
      _tunnelMetricsTimer = null;
      return;
    }
    _tunnelMetricsTimer ??= Timer.periodic(
      const Duration(seconds: 1),
      (_) => _refreshTunnelMetrics(),
    );
  }

  Future<void> _refreshTunnelMetrics() async {
    if (isConnecting ||
        _tunnelMetricsRefreshInFlight ||
        (tunnelState.phase != VpnRuntimePhase.connected &&
            !tunnelState.isWireGuardRecovery)) {
      return;
    }
    _tunnelMetricsRefreshInFlight = true;
    final VpnRuntimeState requestedFor = tunnelState;
    try {
      final VpnRuntimeState refreshed = await _tunnel.getState();
      if (identical(tunnelState, requestedFor)) {
        _onTunnelState(refreshed);
      }
    } catch (_) {
      // Statistics are informative only. Never tear down a proven tunnel or
      // replace its precise state because one metrics sample was unavailable.
    } finally {
      _tunnelMetricsRefreshInFlight = false;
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

  /// A 401 ends the session unless a guest renewal replaces its token. The
  /// [owner] of the failing connection or identity work may hand its session
  /// over to that renewal. Returns true when the token was renewed: the
  /// caller's operation is then retired. A renewal that cannot run now (another
  /// owner, network, server or Keystore unavailable, Retry-After) keeps the
  /// session, its tunnel and a notice, and aborts the caller; a later request
  /// renews it. Without [allowGuestRenewal] (the retry after a renewal, whose
  /// new token is refused too) nothing is renewed again: the session is kept
  /// with the same notice instead of looping.
  Future<bool> _handleSessionFailure(
    ApiFailure error,
    SessionOperation operation, {
    Object? owner,
    bool allowGuestRenewal = true,
  }) async {
    operation.check();
    if (error.code != 'unauthorized' && error.statusCode != 401) return false;
    if (profile?.isGuest == true) {
      switch (allowGuestRenewal
          ? await _renewGuestSession(owner: owner)
          : _GuestRecovery.busy) {
        case _GuestRecovery.admitted:
          return true;
        case _GuestRecovery.deferred || _GuestRecovery.busy:
          // Busy: a reset, purchase or another connection owns this moment.
          operation.check();
          _noticeGuestUnavailable();
          notifyListeners();
          throw const SessionOperationCancelled();
        case _GuestRecovery.pending ||
            _GuestRecovery.refused ||
            _GuestRecovery.denied:
          operation.check();
      }
    }
    await _terminateSession(expired: true);
    return false;
  }

  /// One request to native code about the access of [identity]'s session
  /// ([upgrade]: converts it first; [force]: renews it whatever the device
  /// clock says, unless native code already holds another access than the
  /// [refusedAccess]), sent after the requests before it so that their answers
  /// are adopted in order. [userId] is null while the account is not known
  /// yet. A request no longer [wanted] is not sent.
  ///
  /// Only a refusal of the session (session_unauthorized,
  /// session_refresh_expired) ends it. Any other failure, and a native answer
  /// that takes longer than [_renewalWaitLimit] (native code may hold its
  /// renewal lock on a silent network), keeps the local session: it is
  /// temporary, and names this phone's storage when it is the cause. Only a
  /// bridge without these methods (or refusing a session it never renewed)
  /// leaves the historical behaviour.
  Future<(_Freshness, SessionRenewal?)> _askRenewal(
    _SessionIdentity identity, {
    required bool upgrade,
    required bool Function() wanted,
    String? userId,
    bool force = false,
    String? refusedAccess,
  }) {
    final SessionRenewalStore? store = _renewalStore;
    if (store == null || (upgrade && userId == null)) {
      return Future.value((_Freshness.unsupported, null));
    }
    final Future<(_Freshness, SessionRenewal?)> result = _renewals.then((
      _,
    ) async {
      if (!wanted()) return (_Freshness.unsupported, null);
      try {
        final SessionRenewal renewal =
            await (upgrade
                    ? store.upgradeSession(userId: userId!)
                    : store.ensureFreshSession(
                        userId: userId,
                        force: force,
                        refusedAccessToken: force ? refusedAccess : null,
                      ))
                .timeout(_renewalWaitLimit);
        identity.renewal = renewal.renewable
            ? _AccessRenewal.renewable
            : _AccessRenewal.classic;
        if (upgrade) identity.upgradeSettled = true;
        return (_Freshness.fresh, renewal);
      } on SessionRenewalFailure catch (failure) {
        switch (failure.error) {
          case SessionRenewalError.unauthorized ||
              SessionRenewalError.refreshExpired:
            if (upgrade) identity.upgradeSettled = true;
            return (_Freshness.refused, null);
          case SessionRenewalError.invalid when upgrade:
            // A malformed conversion is a client defect, which native code
            // logs without any value: it is not asked again.
            identity.upgradeSettled = true;
            return (_Freshness.unsupported, null);
          // Native code keeps a conversion owed, or its renewal state. It
          // names a delay before the next request once the service answered.
          case SessionRenewalError.unavailable
              when failure.retryAfterSeconds == null:
            return (_Freshness.unreachable, null);
          case SessionRenewalError.unavailable || SessionRenewalError.invalid:
            return (_Freshness.unavailable, null);
        }
      } on NativeVpnException catch (error) {
        if (identity.renewal != _AccessRenewal.renewable &&
            (error.code == 'native_bridge_unavailable' ||
                error.code == 'invalid_arguments')) {
          if (upgrade) identity.upgradeSettled = true;
          return (_Freshness.unsupported, null);
        }
        return (_Freshness.ofNativeFailure(error.code), null);
      } on TimeoutException {
        return (_Freshness.unreachable, null);
      } catch (_) {
        return (_Freshness.unavailable, null);
      }
    });
    _renewals = result.then<void>((_) {}, onError: (Object _, StackTrace _) {});
    return result;
  }

  /// Asks native code for the current access of the session ([upgrade]:
  /// converts it first) and adopts it in place. Any request already under way
  /// for this session answers a plain one: sent behind it, a second one would
  /// make a silent network be waited for twice.
  Future<_Freshness> _refreshAccess(
    _SessionIdentity identity, {
    bool upgrade = false,
    bool force = false,
    String? refusedAccess,
  }) {
    final _AccessRequest? underWay = _accessRequest;
    if (underWay != null &&
        !upgrade &&
        !force &&
        identical(underWay.identity, identity)) {
      return underWay.outcome;
    }
    final _AccessRequest request = _AccessRequest(
      identity,
      _requestAccess(
        identity,
        upgrade: upgrade,
        force: force,
        refusedAccess: refusedAccess,
      ),
    );
    _accessRequest = request;
    return request.outcome.whenComplete(() {
      if (identical(_accessRequest, request)) _accessRequest = null;
    });
  }

  Future<_Freshness> _requestAccess(
    _SessionIdentity identity, {
    required bool upgrade,
    required bool force,
    String? refusedAccess,
  }) async {
    bool current() =>
        !_disposed &&
        sessionTermination == null &&
        identical(_identityOf(_session), identity);
    final (outcome, renewal) = await _askRenewal(
      identity,
      upgrade: upgrade,
      force: force,
      refusedAccess: refusedAccess,
      userId: profile?.userId,
      wanted: current,
    );
    // A session ended or replaced meanwhile decides nothing from this answer.
    if (!current()) return _Freshness.unsupported;
    if (renewal != null) _adoptRenewal(identity, renewal);
    return outcome;
  }

  /// Adopts the access native code returned for [identity]'s session, while
  /// it is the current one. The session keeps its identity: work in flight
  /// continues with the new token.
  void _adoptRenewal(_SessionIdentity identity, SessionRenewal renewal) {
    final AuthSession? current = _session;
    if (_disposed ||
        current == null ||
        sessionTermination != null ||
        !identical(_identityOf(current), identity)) {
      return;
    }
    final AuthSession next = renewal.session;
    if (next.accessToken == current.accessToken &&
        next.expiresAt == current.expiresAt) {
      return;
    }
    _sessionIdentities[next] = identity;
    if (identical(_registeredSession, current)) _registeredSession = next;
    _session = next;
    // Billing (syncAccount) and diagnostics (setSession) take it from here.
    notifyListeners();
  }

  /// Converts a personal session once it is established (sign-in,
  /// registration, Google admission, restoration). No rotation interrupts an
  /// interactive security flow: behind a pending Google intent (and its
  /// Turnstile challenge) it waits for the intent to end (_googleChanged).
  void _scheduleSessionUpgrade() {
    final _SessionIdentity? identity = _identityOf(_session);
    if (_disposed ||
        identity == null ||
        !_personalSession ||
        sessionTermination != null ||
        _renewalStore == null ||
        identity.renewal == _AccessRenewal.renewable ||
        identity.upgradeSettled ||
        identity.upgrading ||
        _googleAuth.hasPendingIntent) {
      return;
    }
    identity.upgrading = true;
    unawaited(() async {
      try {
        // A refused conversion means its access is refused: an expiry.
        if (await _refreshAccess(identity, upgrade: true) ==
                _Freshness.refused &&
            identical(_identityOf(_session), identity)) {
          await _terminateSession(expired: true);
        }
      } finally {
        identity.upgrading = false;
      }
    }());
  }

  /// Back in the foreground: a conversion still owed is asked again, and a
  /// renewable session takes its current access, renewed first when it
  /// expires soon (or by a background renewal meanwhile).
  Future<void> _refreshPersonalSessionOnResume() async {
    final _SessionIdentity? identity = _identityOf(_session);
    if (identity == null) return;
    if (identity.renewal != _AccessRenewal.renewable) {
      _scheduleSessionUpgrade();
      return;
    }
    if (await _refreshAccess(identity) == _Freshness.refused &&
        identical(_identityOf(_session), identity)) {
      await _terminateSession(expired: true);
    }
  }

  /// A session that native code renews, or has not described yet, and whose
  /// access expires within five minutes: an authenticated operation renews it
  /// first ([_renewAccessForOperation]).
  /// A rotation not needed yet waits for an interactive security flow.
  bool get _accessDueForRenewal {
    final AuthSession? session = _session;
    if (session == null ||
        !_personalSession ||
        !_mayOutliveItsAccess(_identityOf(session)!) ||
        !_accessExpiring(session)) {
      return false;
    }
    return !session.expiresAt.isAfter(DateTime.now()) ||
        !_googleAuth.hasPendingIntent;
  }

  /// False when the session changed or native code refused it (expiry).
  /// After a temporary failure the operation starts
  /// anyway: the server's dates, not the device clock, judge its access.
  Future<bool> _renewAccessForOperation() async {
    final _SessionIdentity identity = _identityOf(_session)!;
    final outcome = await _refreshAccess(identity);
    if (_disposed || !identical(_identityOf(_session), identity)) return false;
    if (outcome != _Freshness.refused) return true;
    await _terminateSession(expired: true);
    return false;
  }

  /// Before restoring [expired], native code may renew its access: a
  /// renewable session outlives it. A temporary failure keeps the session
  /// pending, with a notice; any other outcome settles it as at startup.
  Future<bool> _renewExpiredAccess(
    AuthSession expired,
    SessionOperation operation,
  ) async {
    final _SessionIdentity identity = _identityOf(expired)!;
    final _Freshness outcome =
        _renewalStore == null || identity.renewal == _AccessRenewal.classic
        ? _Freshness.unsupported
        : await _refreshAccess(identity);
    operation.check();
    final AuthSession? current = _session;
    if (current == null || !identical(_identityOf(current), identity)) {
      throw const SessionOperationCancelled();
    }
    if (outcome == _Freshness.fresh && _sessionLive(current)) return true;
    if (outcome.isTemporary) {
      _noticeRenewalUnavailable(outcome);
      await _findTunnelWithoutRenewal(outcome);
      operation.check();
      return false;
    }
    if (identical(current, _registeredSession)) {
      await _terminateSession(expired: true);
      return false;
    }
    // Its guest, if any, reenters the restoration this renewal belongs to.
    _accountRestorationOwner = null;
    await _settleExpiredSession(current, operation);
    return false;
  }

  /// Sends [request] with the current access token. A 401 on a personal
  /// session (or one still being restored) forces one renewal by native code,
  /// whatever the device clock says, shared by every 401 to that token: the
  /// request is sent again only with a different token. Otherwise the 401
  /// ends the session as before. A temporary renewal failure keeps the
  /// session: the request then fails like the network.
  ///
  /// [check] throws once the command that needs [request] is no longer
  /// wanted. It runs before each sending: the renewal can last, and what was
  /// cancelled meanwhile is never sent again.
  Future<T> _authorized<T>(
    Future<T> Function(String token) request, {
    required void Function() check,
  }) async {
    final AuthSession? session = _session;
    if (session == null) throw const SessionOperationCancelled();
    try {
      check();
      return await request(session.accessToken);
    } on ApiFailure catch (error) {
      if (error.code != 'unauthorized' && error.statusCode != 401) rethrow;
      final String? renewed = await _accessAfterUnauthorized(session);
      if (renewed == null) rethrow;
      check();
      return request(renewed);
    }
  }

  Future<String?> _accessAfterUnauthorized(AuthSession used) async {
    final _SessionIdentity identity = _identityOf(used)!;
    final AuthSession? current = _session;
    // A guest renewed ahead of its end already holds another token.
    if (!_disposed &&
        profile?.isGuest == true &&
        identical(_identityOf(current), identity) &&
        current!.accessToken != used.accessToken) {
      return current.accessToken;
    }
    if (_disposed ||
        current == null ||
        !_renewalOwner(identity) ||
        (profile != null && !_personalSession) ||
        // A classic session whose conversion was answered: nothing renews it.
        (identity.upgradeSettled &&
            identity.renewal != _AccessRenewal.renewable)) {
      return null;
    }
    // Another request already took a different access.
    if (current.accessToken != used.accessToken) return current.accessToken;
    // Concurrent 401s to one access share one renewal: a rotation retires the
    // previous access at once, so a second one would refuse the first retry.
    final _UnauthorizedRenewal? shared = _unauthorizedRenewal;
    final Future<_Freshness> renewal;
    if (shared != null &&
        shared.refused == used.accessToken &&
        identical(shared.identity, identity)) {
      renewal = shared.outcome;
    } else {
      renewal = _replaceRefusedAccess(identity, used.accessToken);
      final _UnauthorizedRenewal entry = _UnauthorizedRenewal(
        used.accessToken,
        identity,
        renewal,
      );
      _unauthorizedRenewal = entry;
      unawaited(
        renewal.then<void>(
          (_) {
            if (identical(_unauthorizedRenewal, entry)) {
              _unauthorizedRenewal = null;
            }
          },
          onError: (Object _, StackTrace _) {
            if (identical(_unauthorizedRenewal, entry)) {
              _unauthorizedRenewal = null;
            }
          },
        ),
      );
    }
    final _Freshness outcome = await renewal;
    if (outcome.isTemporary) throw _renewalFailure(outcome);
    final String? renewed = _session?.accessToken;
    return outcome == _Freshness.fresh &&
            _renewalOwner(identity) &&
            renewed != used.accessToken
        ? renewed
        : null;
  }

  /// Asks native code for another access than the [refused] one.
  Future<_Freshness> _replaceRefusedAccess(
    _SessionIdentity identity,
    String refused,
  ) async {
    if (profile != null && identity.renewal != _AccessRenewal.renewable) {
      // A conversion still owed (perhaps lost on its way back) is resumed:
      // the access it replaces is refused once the server has converted it.
      final _Freshness converted = await _refreshAccess(
        identity,
        upgrade: true,
      );
      // A session converted before this process has nothing to convert: native
      // code gives back the access it stores, here the refused one.
      if (converted != _Freshness.fresh ||
          identity.renewal != _AccessRenewal.renewable ||
          _session?.accessToken != refused) {
        return converted;
      }
    }
    return _refreshAccess(identity, force: true, refusedAccess: refused);
  }

  bool _renewalOwner(_SessionIdentity identity) =>
      _renewalStore != null && identical(_identityOf(_session), identity);

  /// Diagnostics send with the session's access: one that expires soon is
  /// renewed first. Nothing else changes (no notice, no end of session).
  Future<void> _freshAccessForDiagnostics() async {
    if (_accessDueForRenewal) await _refreshAccess(_identityOf(_session)!);
  }

  /// A billing request sent with [token]. When it is the current personal
  /// session's access, it is renewed first if it expires soon, and a 401
  /// forces one renewal and one retry ([_authorized]). A guest's follows its
  /// own resume path ([_guestBillingRequest]). Any other token (a session
  /// ended meanwhile) is sent as it is, as before.
  Future<T> _billingRequest<T>(
    String token,
    Future<T> Function(String token) request,
  ) {
    final SessionOperation operation = _sessionOperation;
    // Read, or a purchase verified again: each gives the same answer twice.
    return _sendBillingRequest(
      token,
      (access) => _resendPassingRefusal(
        () => request(access),
        check: () {
          if (!_sameSession(operation)) throw const SessionOperationCancelled();
        },
        harmless: true,
      ),
    );
  }

  Future<T> _sendBillingRequest<T>(
    String token,
    Future<T> Function(String token) request,
  ) async {
    final AuthSession? session = _session;
    if (session != null &&
        session.accessToken == token &&
        profile?.isGuest == true) {
      return _guestBillingRequest(request, token);
    }
    if (session == null || session.accessToken != token || !_personalSession) {
      return request(token);
    }
    final _SessionIdentity identity = _identityOf(session)!;
    final SessionOperation operation = _sessionOperation;
    if (_accessDueForRenewal) await _refreshAccess(identity);
    if (!identical(_identityOf(_session), identity)) return request(token);
    return _authorized(request, check: operation.check);
  }

  /// The session lineage whose guest access each billing request, known by the
  /// type of its answer, had renewed, until that same request is accepted: a
  /// renewed access that it is refused too is not renewed again, as each
  /// renewal makes billing start over.
  final Map<Type, Object> _guestBillingRenewals = <Type, Object>{};

  /// A guest's 401 renews its access, as it does for any other request. The
  /// renewed session is a new scope for billing, which reads everything again:
  /// the refused request is not sent twice. Not renewed, it fails like the
  /// service, which has answered, or like the renewal itself: the network is
  /// only to blame for what it has prevented.
  Future<T> _guestBillingRequest<T>(
    Future<T> Function(String token) request,
    String token,
  ) async {
    const ApiFailure unavailable = ApiException(
      statusCode: 503,
      errorCode: 'server_error',
    );
    final SessionOperation operation = _sessionOperation;
    try {
      final T answer = await request(token);
      if (operation.isCurrent) _guestBillingRenewals.remove(T);
      return answer;
    } on ApiFailure catch (error) {
      if (error.code != 'unauthorized' && error.statusCode != 401) rethrow;
      operation.check();
      final AuthSession? current = _session;
      if (current != null && current.accessToken != token) {
        // Sent while the token that replaces this one was being stored: that
        // new token has been refused nothing yet.
        return _sendBillingRequest(current.accessToken, request);
      }
      if (identical(_guestBillingRenewals[T], operation.lineage) &&
          _guestRenewal == null) {
        throw unavailable;
      }
      _guestBillingRenewals[T] = operation.lineage;
      final Object? action = _guestActionOwner;
      final Object? owner = action is _GuestPurchaseAction ? action : null;
      final bool restoring = _billing.isRestoring;
      final bool joined = _guestRenewal != null;
      _guestRecoveryFailure = null;
      _GuestRecovery recovery = await _renewGuestSession(owner: owner);
      if (joined && recovery == _GuestRecovery.busy) {
        // Asked by another request, which could not act for this purchase or
        // restoration.
        operation.check();
        recovery = await _renewGuestSession(owner: owner);
      }
      switch (recovery) {
        case _GuestRecovery.admitted:
          // A restoration goes on in the new session. The purchase asked for
          // ends with the retired one, and is to be asked again.
          if (owner != null &&
              !restoring &&
              identical(owner, _guestActionOwner)) {
            _guestMessage = 'guest.serviceUnavailable';
          }
          throw const SessionOperationCancelled();
        case _GuestRecovery.deferred || _GuestRecovery.busy:
          _guestBillingRenewals.remove(T);
          operation.check();
          throw _guestRecoveryFailure ?? unavailable;
        case _GuestRecovery.pending ||
            _GuestRecovery.refused ||
            _GuestRecovery.denied:
          _guestBillingRenewals.remove(T);
          operation.check();
          await _terminateSession(expired: true);
          rethrow;
      }
    }
  }

  /// The access could not be renewed for now ([outcome]): the session stays,
  /// and the user is asked to try again.
  void _noticeRenewalUnavailable(_Freshness outcome) {
    // A start tried meanwhile has just said why it failed.
    if (connectionFailure == null) {
      _setApiFailureNotice(_renewalFailure(outcome));
    }
  }

  static ApiNetworkException _renewalFailure(_Freshness outcome) =>
      outcome.storageCode == null
      ? const ApiNetworkException()
      : _RenewalStorageFailure(outcome.storageCode!);

  /// Names the storage of this phone when it, and not the network, kept an
  /// access from being renewed. False for any other [failure].
  bool _noticeRenewalStorage(ApiFailure failure) {
    if (failure is! _RenewalStorageFailure) return false;
    notice = _nativeNotice(failure.storageCode);
    return true;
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
    if (_guestMessage == advice) _guestMessage = null;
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
  /// ([_connectCachedWireGuard]): a [failure] of the network itself,
  /// WireGuard chosen, and entries this device keeps, still valid, for
  /// [locationId], as native code reads them now. Never under OpenVPN: the
  /// last proven profile, the only one started without the API, is then
  /// most often an OpenVPN one. Whether it is a WireGuard profile for
  /// [locationId] is not known here (cached_profile_unavailable).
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
      !account.isGuest &&
      !account.profileRedacted &&
      account.canManageAccount &&
      account.emailVerified == false;

  void _noteUnconfirmedAddress() {
    final UserProfile? account = profile;
    if (account == null ||
        account.isGuest ||
        account.profileRedacted ||
        !account.canManageAccount) {
      return;
    }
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
    _guestRetryDelay?.timer.cancel();
    _guestRenewalDelay?.timer.cancel();
    _endOfflineStart();
    _billing.removeListener(_guestBillingChanged);
    _billing.removeListener(_smartDnsBillingChanged);
    _billing.dispose();
    if (_timingObserver != null) {
      ConnectionTiming.observerFactories.remove(_timingObserver);
    }
    _diagnostics?.removeListener(_diagnosticsChanged);
    _diagnostics?.dispose();
    _sessionOperation.invalidate();
    _invalidateListRefreshes();
    _resetMigration();
    _tunnelMetricsTimer?.cancel();
    _tunnelSubscription.cancel();
    _apiAnswered?.removeListener(_onApiAnswered);
    super.dispose();
  }

  void _invalidateListRefreshes() {
    _locationsRefreshGeneration++;
    _capacityRejectedLocations.clear();
    _devicesRefreshGeneration++;
    isLoadingLocations = false;
    isLoadingDevices = false;
  }
}

class _OpenVpnRevocationHandled implements Exception {
  const _OpenVpnRevocationHandled();
}

/// Billing requests of a store that renews sessions: each one goes through
/// [_send], which renews the current session's access when needed.
class _RenewingBillingApi implements BillingApiRepository {
  const _RenewingBillingApi(this._inner, this._send);

  final BillingApiRepository _inner;
  final Future<T> Function<T>(
    String token,
    Future<T> Function(String token) request,
  )
  _send;

  @override
  Future<BillingSubscription> getSubscription(String token) =>
      _send(token, _inner.getSubscription);

  @override
  Future<BillingPurchaseContext> getPurchaseContext(String token) =>
      _send(token, _inner.getPurchaseContext);

  @override
  Future<BillingVerification> verifyPurchase({
    required String token,
    required String purchaseToken,
  }) => _send(
    token,
    (access) =>
        _inner.verifyPurchase(token: access, purchaseToken: purchaseToken),
  );
}

/// What native code last reported about renewing a session.
enum _AccessRenewal { unknown, classic, renewable }

/// One account session across the renewals of its access token (contract
/// session-renewal): work started with a previous token continues with the
/// renewed one. Any other session has its own, even with an equal token: a
/// login, a session read back from storage, a guest admission or a guest
/// token renewal.
class _SessionIdentity {
  _AccessRenewal renewal = _AccessRenewal.unknown;
  // The conversion was answered (or cannot be asked): this process does not
  // ask it again. A temporary failure leaves it owed.
  bool upgradeSettled = false;
  bool upgrading = false;
  // A session the server opened here became the one of this app.
  bool adopted = false;
}

/// How a request to native code about the current access ended.
enum _Freshness {
  /// The access native code returned was adopted, renewed or not.
  fresh,

  /// A temporary failure: the local session is kept.
  unavailable,

  /// The same without any answer of the service: a prepared tunnel may start
  /// without it ([OfflineTunnel]).
  unreachable,

  /// The same because the storage of this phone could not be read, or could
  /// not be written (a full phone): nothing was asked of the service.
  storageUnreadable('secure_storage_read_failed'),
  storageUnwritable('secure_storage_write_failed'),

  /// The session can no longer be renewed: it ends as an expiry.
  refused,

  /// Nothing renews it here (no native owner, a stale request, a defect):
  /// the historical behaviour applies.
  unsupported;

  const _Freshness([this.storageCode]);

  factory _Freshness.ofNativeFailure(String code) => switch (code) {
    'secure_storage_read_failed' ||
    'secure_storage_corrupt' => storageUnreadable,
    'secure_storage_write_failed' => storageUnwritable,
    _ => unavailable,
  };

  /// The native code that names the storage failure to the user.
  final String? storageCode;

  bool get isTemporary =>
      this == unavailable || this == unreachable || storageCode != null;
}

/// A request without an access to send it with: the storage of this phone kept
/// native code from renewing it. Handled like a request the network left
/// unanswered (the session stays, a saved profile may still start), except
/// for its message.
class _RenewalStorageFailure extends ApiNetworkException {
  const _RenewalStorageFailure(this.storageCode);

  final String storageCode;
}

/// A request to native code about the access of [identity]'s session.
class _AccessRequest {
  _AccessRequest(this.identity, this.outcome)
    : answered = outcome
          .then(
            (result) => result != _Freshness.unreachable,
            onError: (Object _, StackTrace _) => true,
          )
          .timeout(VpnDeviceDoubt._doubtWait, onTimeout: () => false);
  final _SessionIdentity identity;
  final Future<_Freshness> outcome;

  /// False once it ended without an answer of the service, or stayed so for as
  /// long as a connection that does not need the API waits for it, whenever
  /// that connection was asked for.
  final Future<bool> answered;
}

/// The renewal asked after a 401 to [refused], in [identity]'s session.
class _UnauthorizedRenewal {
  _UnauthorizedRenewal(this.refused, this.identity, this.outcome);
  final String refused;
  final _SessionIdentity identity;
  final Future<_Freshness> outcome;
}

/// Identity work in flight. Only a device revocation shows as such in the
/// device list; an identity reset or an OpenVPN cleanup retry does not.
class _IdentityMutation {
  _IdentityMutation({this.revokesDevice = false});
  final bool revokesDevice;
}

class _IdentityOperation extends SessionOperation {
  _IdentityOperation(this.session, this.matches);
  final SessionOperation session;
  final bool Function() matches;
  @override
  bool get isCurrent => super.isCurrent && session.isCurrent && matches();
  @override
  void check() {
    if (!isCurrent) throw const SessionOperationCancelled();
  }
}

class _ControllerFailure implements Exception {
  const _ControllerFailure(
    this.code, {
    this.arguments = const <String, Object?>{},
  });

  final String code;
  final Map<String, Object?> arguments;
}

class _LocationPreparation {
  const _LocationPreparation({
    required this.ready,
    required this.migrated,
    this.context,
    this.amneziaDevice,
  }) : missingDevice = false;

  final VpnDevice? amneziaDevice;
  final bool missingDevice;

  const _LocationPreparation.ready({
    this.amneziaDevice,
    this.missingDevice = false,
  }) : ready = true,
       migrated = false,
       context = null;

  final bool ready;
  final bool migrated;
  final _MigrationContext? context;
}

/// What the storage refused to work that native code still answered.
class _RefusedStep extends NativeVpnException {
  const _RefusedStep(super.code);
}

/// Ephemeral ownership only; the encrypted migration wire format is unchanged.
class _MigrationContext extends SessionOperation {
  _MigrationContext({
    required this.session,
    required this.userId,
    required this.identity,
    required this.deviceId,
    required this.matchesAccount,
    required this.matches,
  });
  final SessionOperation session;
  final String userId;
  // Its requests send the session's current access token.
  final _SessionIdentity identity;
  final String? deviceId;
  final bool Function() matchesAccount;
  final bool Function() matches;
  DeviceLocationMigration? value;
  Object? connectionOwner;

  bool get isAccountCurrent => session.isCurrent && matchesAccount();

  void checkAccount() {
    if (!isAccountCurrent) throw const SessionOperationCancelled();
  }

  @override
  bool get isCurrent => super.isCurrent && isAccountCurrent && matches();

  @override
  void check() {
    if (!isCurrent) throw const SessionOperationCancelled();
  }

  @override
  Future<void> wait(Future<void> pending) => session.wait(super.wait(pending));
}
