// The whole Dart side of the app between its two borders: the real controller,
// store, bridge, Google and billing controllers and API client, on a phone and
// a server that keep what they are told, as native code and the API do.
//
// [WholeApp.asked] lists every request that crosses a border, in order. One or
// two of them can be refused once ([WholeApp.refuse]): the same flow, played
// with and without that refusal, says what one passing failure costs the user.
import 'dart:async';
import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/core/api_client.dart';
import 'package:fuzevpn_android/core/diagnostics.dart';
import 'package:fuzevpn_android/core/google_credentials.dart';
import 'package:fuzevpn_android/native_vpn_bridge.dart';
import 'package:fuzevpn_android/play_billing_bridge.dart';

import '../core/amneziawg_fixtures.dart';

const guest = 'guest-a';
const account = 'account-b';
const guestSecret = 'AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8';
const farDate = '2099-01-01T00:00:00Z';
const pastDate = '2000-01-01T00:00:00Z';
String dateIn(Duration delay) =>
    DateTime.now().toUtc().add(delay).toIso8601String();
const wireGuardKey = 'AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=';
const amneziaKey = 'AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=';
const renewedKey = 'BQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQU=';
const renewedAmneziaKey = 'BwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwcHBwc=';

/// One border refuses the [occurrence]th request named [name] and those just
/// after it, [times] in all, or every one of them while it is [lasting].
class Refusal {
  Refusal(
    this.name,
    this.occurrence,
    this.failure, {
    this.times = 1,
    this.onMet,
  }) : lasting = false;
  Refusal.lasting(this.name, this.failure, {this.onMet})
    : occurrence = 1,
      times = 1,
      lasting = true;
  final bool lasting;
  final String name;
  final int occurrence, times;

  /// A code for the phone, an [ApiHttpResponse] or an error for the server.
  final Object failure;

  /// Called as the first request is refused.
  final void Function()? onMet;

  /// How often it was met.
  int met = 0;
}

/// The server did what it was asked; its answer never arrived.
class LostAnswer {
  const LostAnswer();
}

class WholeApp {
  WholeApp(this.tester) {
    phone = Phone(this);
    server = Server(this);
  }

  final WidgetTester tester;
  late final Phone phone;
  late final Server server;
  late VpnAppController controller;
  bool _started = false;

  final asked = <String>[];
  final deviceReadStatuses = <int>[];
  final _askedAt = <DateTime>[];
  final _refusals = <Refusal>[];
  final _seen = <String, int>{};

  /// Forgets what was asked so far, and refuses [refusal] from now on, and
  /// [another] request.
  void refuse(Refusal? refusal, [Refusal? another]) {
    asked.clear();
    deviceReadStatuses.clear();
    _askedAt.clear();
    _seen.clear();
    _refusals
      ..clear()
      ..addAll([?refusal, ?another]);
  }

  /// How often [name] was asked again in the [delay] after its [occurrence]th
  /// time.
  int askedAgainWithin(Duration delay, String name, int occurrence) {
    final times = [
      for (final (index, other) in asked.indexed)
        if (other == name) _askedAt[index],
    ].skip(occurrence - 1);
    if (times.isEmpty) return 0;
    final end = times.first.add(delay);
    return times.skip(1).where((at) => at.isBefore(end)).length;
  }

  Object? _refused(String name) {
    asked.add(name);
    _askedAt.add(tester.binding.clock.now());
    final occurrence = _seen[name] = (_seen[name] ?? 0) + 1;
    final refusal = _refusals
        .where((refusal) => refusal.name == name)
        .firstOrNull;
    if (refusal == null) return null;
    if (!refusal.lasting &&
        (occurrence < refusal.occurrence || refusal.met == refusal.times)) {
      return null;
    }
    if (++refusal.met == 1) refusal.onMet?.call();
    return refusal.failure;
  }

  /// Opens the app on what the phone keeps.
  void open() {
    phone.listen();
    // The storage counts the time that passes here too.
    final opened = tester.binding.clock.now();
    Duration clock() => tester.binding.clock.now().difference(opened);
    final bridge = NativeVpnBridge(
      confirmVpnUse: () async => true,
      storageClock: clock,
    );
    final store = NativeSecureStore(bridge);
    final google = NativeGoogleCredentialGateway();
    controller = VpnAppController(
      api: ApiClient(
        baseUri: Uri.parse('https://api.example.test/'),
        transport: server,
      ),
      sessionStore: store,
      preferences: store,
      tunnel: bridge,
      billingGateway: NativePlayBillingGateway(),
      googleGateway: google,
      googlePendingStore: google,
      diagnostics: DiagnosticService(
        transport: server,
        baseUri: Uri.parse('https://api.example.test/'),
        scheduleRetries: false,
      ),
      storageClock: clock,
    );
    _started = true;
  }

  /// Opens the app and lets its start end.
  Future<void> start() {
    open();
    return play(() => controller.initialize());
  }

  /// Does [step] to its end, then lets the app finish what it began. Its
  /// pauses and its delays pass here at once.
  Future<void> play(Future<void> Function() step) async {
    Object? failure;
    var ended = false;
    unawaited(
      step()
          .then<void>((_) {}, onError: (Object error) => failure = error)
          .whenComplete(() => ended = true),
    );
    for (var second = 0; second < 60 && !ended; second++) {
      await tester.pump(const Duration(seconds: 1));
    }
    if (!ended) fail('This step never ends.');
    if (failure case final Object error) throw error;
    await settle();
  }

  Future<void> settle() => tester.pump(const Duration(seconds: 15));

  Future<void> close() async {
    if (_started) controller.dispose();
    await tester.pump(const Duration(minutes: 2));
    phone.leave();
  }
}

/// Native code: its encrypted records, its tunnel and Google Play.
class Phone {
  Phone(this.app);
  final WholeApp app;

  static const _vpn = MethodChannel('com.fuzevpn/android_vpn');
  static const _google = MethodChannel('com.fuzevpn/google_auth');
  static const _billing = MethodChannel('com.fuzevpn/billing');
  static const _device = MethodChannel('com.fuzevpn/device');
  static const _states = EventChannel('com.fuzevpn/android_vpn/events');
  static const _purchases = EventChannel('com.fuzevpn/billing/events');

  // Records.
  String? pendingSession, activeAccount;
  final sessions = <String, String>{};
  final renewable = <String>{};
  String? guestCredential, pendingGuestCredential;
  bool guestAutoResume = false;
  final guestHomes = <String>{};
  final devices = <String, String>{};
  final moves = <String, String>{};
  final verificationNeeded = <String, bool>{};
  final choices = <String, Object?>{};
  final profiles = <String>{};
  final identities = <String>{};
  final stealth = <String, Map<String, Object>>{};
  String? googleTicket;
  bool certificate = false;

  /// What the user answers Android about this VPN.
  bool permission = true;

  /// What was kept is lost for good, for each of these reads.
  final lost = <String>{};

  /// The certificate kept is over: the API renews it.
  bool certificateExpired = false;

  /// The certificate request that waits for its answer, and all those given.
  String? pendingCsr;
  final csrGiven = <String>[];

  /// The OpenVPN identity of this account was revoked, and is still here.
  String? revokedCertificate;
  final keys = <String, String>{}, amneziaKeys = <String, String>{};
  int identityUse = 0, _csrs = 0;

  /// The place of the profile the quick tile offers.
  String? tilePlace, _leftPlace;

  /// Its storage cannot keep the end of a session: the app sends it.
  bool cannotLogOut = false;

  // Not records.
  Map<String, Object?> tunnel = {'status': 'idle'};
  final ends = <String>[];
  final logouts = <String>[];
  final owned = <Map<String, Object?>>[];
  bool stealthEngine = false;
  bool amneziaEngine = false;

  /// Unknown, the app prepares no diagnostic report.
  String? appVersion;

  /// This network lets Stealth through, and no direct start.
  bool onlyStealthPasses = false;
  MockStreamHandlerEventSink? _stateSink, _purchaseSink;

  TestDefaultBinaryMessenger get _messenger =>
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;

  void listen() {
    _messenger
      ..setMockMethodCallHandler(_vpn, (call) => _answer(call, _vpnCall))
      ..setMockMethodCallHandler(_google, (call) => _answer(call, _googleCall))
      ..setMockMethodCallHandler(
        _billing,
        (call) => _answer(call, _billingCall),
      )
      // No update has kept its network from this app.
      ..setMockMethodCallHandler(
        _device,
        (call) async => call.method == 'networkMaybeCut' ? false : null,
      )
      ..setMockStreamHandler(
        _states,
        MockStreamHandler.inline(
          onListen: (_, sink) {
            _stateSink = sink;
          },
        ),
      )
      ..setMockStreamHandler(
        _purchases,
        MockStreamHandler.inline(
          onListen: (_, sink) {
            _purchaseSink = sink;
          },
        ),
      );
  }

  /// This phone holds a guest admitted before, with its device.
  void keepGuest({String expiresAt = farDate, bool device = true}) {
    guestCredential = guestSecret;
    guestAutoResume = true;
    guestHomes.add(guest);
    _keep(guest, expiresAt, device ? const {'wireguard'} : null);
  }

  /// This phone holds an account signed in before, whose session native code
  /// renews.
  void keepAccount({
    String expiresAt = farDate,
    Set<String>? profiles = const {'wireguard'},
  }) {
    renewable.add(account);
    _keep(account, expiresAt, profiles);
  }

  void _keep(String user, String expiresAt, Set<String>? profiles) {
    sessions[user] = jsonEncode(
      app.server.openSession(
        user,
        expiresAt: expiresAt,
        credential: user == guest ? guestSecret : null,
      ),
    );
    activeAccount = user;
    choices['Location'] = 'frankfurt-01';
    if (profiles == null) return;
    devices[user] = 'device-a';
    tilePlace = 'frankfurt-01';
    identities.add('$user/wg');
    app.server.enroll(user, profiles: profiles);
  }

  /// Google Play holds a purchase made by [user].
  void ownPurchase(String user) {
    app.server.purchases['purchase-0'] = user;
    owned.add({
      'productId': 'premium',
      'purchaseToken': 'purchase-0',
      'state': 'purchased',
      'obfuscatedAccountId': 'owner-$user',
      'acknowledged': true,
    });
  }

  /// Google Play takes a purchase, and tells the app.
  void buy(String owner) {
    final purchase = {
      'productId': 'premium',
      'purchaseToken': 'purchase-1',
      'state': 'purchased',
      'obfuscatedAccountId': owner,
      'acknowledged': true,
    };
    owned.add(purchase);
    scheduleMicrotask(
      () => _purchaseSink?.success({
        'type': 'purchases',
        'purchases': [purchase],
        'obfuscatedAccountId': owner,
      }),
    );
  }

  void leave() {
    _messenger
      ..setMockMethodCallHandler(_vpn, null)
      ..setMockMethodCallHandler(_google, null)
      ..setMockMethodCallHandler(_billing, null)
      ..setMockMethodCallHandler(_device, null)
      ..setMockStreamHandler(_states, null)
      ..setMockStreamHandler(_purchases, null);
  }

  /// What the app would find again after a restart. A session and a credential
  /// count for whom they open, and not for their own random value.
  Map<String, Object?> get records => {
    'session': switch (activeAccount == null
        ? pendingSession
        : sessions[activeAccount]) {
      final String payload => app.server.describe(
        (jsonDecode(payload) as Map)['access_token'] as String,
      ),
      null => null,
    },
    'account': activeAccount,
    'guest credential': app.server.ownerOf(guestCredential),
    'pending guest credential': app.server.ownerOf(pendingGuestCredential),
    'guest resumes': guestAutoResume,
    'guest home': guestHomes.toList(),
    'devices': '$devices',
    'moves': moves.keys.toList(),
    'verification awaited': [
      for (final entry in verificationNeeded.entries)
        if (entry.value) entry.key,
    ],
    'choices': '${{...choices}..remove('ReviewPrompt')}',
    'review': choices['ReviewPrompt'],
    'tile': tilePlace,
    'profiles': profiles.toList()..sort(),
    'identities': identities.toList()..sort(),
    'google ticket': googleTicket != null,
    'certificate': certificate,
    'revoked certificate': revokedCertificate,
  };

  Future<Object?> _answer(
    MethodCall call,
    FutureOr<Object?> Function(String, Map<Object?, Object?>) answer,
  ) async {
    final failure = app._refused('phone:${call.method}');
    // Native code answers for these step by step: with what it did, and what
    // the storage refused.
    if (failure is String && call.method == 'storageClearSession') {
      show({'status': 'idle'});
      return {
        'tunnel_stopped': true,
        'session_cleared': false,
        'storage_error': failure,
      };
    }
    if (failure is String && call.method == 'sessionLogout') {
      return {'logout': 'unsent'};
    }
    if (failure is String && call.method == 'cleanRevokedOpenVpnIdentity') {
      return {..._revocation(account), 'storage_error': failure};
    }
    if (failure is String) throw PlatformException(code: failure);
    if (lost.contains(call.method)) _refuse('secure_storage_corrupt');
    final arguments = call.arguments is Map
        ? (call.arguments as Map).cast<Object?, Object?>()
        : const <Object?, Object?>{};
    return answer(call.method, arguments);
  }

  void show(Map<String, Object?> state) {
    tunnel = state;
    _stateSink?.success(state);
  }

  Map<String, Object?> connectedAt(String location, String protocol) => {
    'status': 'connected',
    'protocol': protocol,
    'location_id': location,
    'location_name': location,
    'connected_at': 1766000000000,
  };

  Map<String, Object?> _revocation(String user) => {
    'account_id': user,
    'device_id': 'device-a',
    'csr_sha256': '0' * 64,
    'tunnel_stopped': true,
  };

  Never _refuse(String code) => throw PlatformException(code: code);

  String _profile(Map<Object?, Object?> a) =>
      '${a['account_id']}/${a['device_id']}/${a['location_id']}/'
      '${a['amnezia'] == true ? 'awg' : 'wg'}';

  Object? _vpnCall(String method, Map<Object?, Object?> a) {
    final user = a['account_id'] as String?;
    final move = '$user/${a['device_id']}';
    switch (method) {
      case 'getState' || 'getDiagnosticSnapshot':
        return tunnel;
      case 'getDiagnosticMetadata':
        return {'app_version': ?appVersion};
      case 'getSystemVpnProtection':
        return {
          'always_on': false,
          'lockdown': false,
          'resume_state': 'unavailable',
        };
      case 'networkReachability':
        return 'online';
      case 'amneziaEngine':
        return amneziaEngine;
      case 'stealthEngine':
        return {
          'available': stealthEngine,
          'version': stealthEngine ? '26.11.9' : null,
        };
      case 'anotherVpnActive' || 'privateDnsProviderOnVpn':
        return false;
      case 'requestInAppReview':
        choices['ReviewPrompt'] = a['reservation'] as String;
        return true;
      case 'listLaunchableApps':
        return [
          {'package': 'org.example.bank', 'label': 'Bank'},
          {'package': 'com.example.game', 'label': 'Game'},
        ];
      case 'getVpnDisclosureStatus':
        return {'accepted': true, 'android_permission': true};
      case 'requestVpnPermission':
        return permission;
      case 'setAppRequest' ||
          'openVpnSettings' ||
          'setNotificationLocale' ||
          'prepareTunnelRequest' ||
          'deferOpenVpnProfileRequests':
        return null;
      case 'leaveQuickTilePlace':
        _leftPlace = tilePlace;
        tilePlace = null;
        return null;
      case 'keepQuickTilePlace':
        tilePlace = _leftPlace;
        return null;

      // The session.
      case 'storageReadSession':
        return activeAccount == null ? pendingSession : sessions[activeAccount];
      case 'storageReadSessionBinding':
        return activeAccount != null
            ? 'account'
            : pendingSession != null
            ? 'pending'
            : null;
      case 'storageWritePendingSession':
        pendingSession = a['payload'] as String;
        activeAccount = null;
        return null;
      case 'storageWriteAccountSession':
        sessions[user!] = a['payload'] as String;
        activeAccount = user;
        pendingSession = null;
        return null;
      case 'storageReplaceGuestSession':
        if (activeAccount != user || sessions[user] == null) {
          _refuse('session_operation_cancelled');
        }
        sessions[user!] = a['payload'] as String;
        return null;
      case 'storageClearSession':
        final reason = a['reason'] as String;
        ends.add(reason);
        pendingSession = activeAccount = null;
        sessions.clear();
        if (reason == 'voluntary') guestAutoResume = false;
        show({'status': 'idle'});
        return {
          'tunnel_stopped': true,
          'session_cleared': true,
          'session_expired': reason == 'expired',
        };
      case 'sessionUpgrade' || 'sessionEnsureFresh':
        final active = user ?? activeAccount;
        final payload = active == null ? null : sessions[active];
        if (payload == null) _refuse('session_unauthorized');
        final json = jsonDecode(payload) as Map<String, dynamic>;
        final access = AuthSession.fromJson(json);
        if (method == 'sessionEnsureFresh' &&
            renewable.contains(active) &&
            (!access.expiresAt.isAfter(DateTime.now()) ||
                (a['force'] == true &&
                    a['refused_access_token'] == access.accessToken))) {
          app.server.live.remove(access.accessToken);
          sessions[active!] = jsonEncode(app.server.openSession(active));
        }
        return {
          'state': renewable.contains(active) ? 'renewable' : 'classic',
          'payload': sessions[active],
        };
      case 'sessionLogout':
        final payload =
            sessions[user ?? activeAccount] ?? pendingSession ?? '{}';
        final stored = (jsonDecode(payload) as Map)['access_token'];
        final token = (a['access_token'] ?? stored) as String?;
        if (token == null || cannotLogOut) return {'logout': 'unsent'};
        logouts.add(token);
        app.server.live.remove(token);
        return {'logout': 'queued'};

      // The guest.
      case 'storageReadGuestCredential':
        return guestCredential;
      case 'storageWriteGuestCredential':
        guestCredential = a['credential'] as String;
        pendingGuestCredential = null;
        return null;
      case 'storageReadPendingGuestCredential':
        return pendingGuestCredential;
      case 'storageWritePendingGuestCredential':
        pendingGuestCredential = a['credential'] as String;
        return null;
      case 'storageClearGuestCredentials':
        guestCredential = pendingGuestCredential = null;
        guestAutoResume = false;
        return null;
      case 'storageReadGuestAutoResume':
        return guestAutoResume;
      case 'storageWriteGuestAutoResume':
        guestAutoResume = a['enabled'] as bool;
        return null;
      case 'storageReadGuestOnboardingCompleted':
        return guestHomes.contains(user);
      case 'storageWriteGuestOnboardingCompleted':
        guestHomes.add(user!);
        return null;

      // The device.
      case 'storageReadCurrentDevice':
        return devices[user];
      case 'storageWriteCurrentDevice':
        devices[user!] = a['device_id'] as String;
        return null;
      case 'storageClearCurrentDevice':
        devices.remove(user);
        return null;
      case 'storageReadLocationMigration':
        return moves[move];
      case 'storageWriteLocationMigration':
        moves[move] = a['payload'] as String;
        return null;
      case 'storageClearLocationMigration':
        moves.remove(move);
        return null;
      case 'getOrCreateWireGuardPublicKey':
        identities.add('$user/wg');
        return keys[user!] ??= wireGuardKey;
      case 'renewRevokedWireGuardKey':
        return keys[user!] = renewedKey;
      case 'getOrCreateAmneziaPublicKey':
        identities.add('$user/awg');
        return amneziaKeys[user!] ??= amneziaKey;
      case 'hasAmneziaIdentity':
        return identities.contains('$user/awg');
      case 'clearAmneziaIdentity':
        identities.remove('$user/awg');
        amneziaKeys[user!] = renewedAmneziaKey;
        profiles.removeWhere((name) => name.endsWith('/awg'));
        return null;
      case 'getOrCreateOpenVpnCsr':
        identities.add('$user/ovpn');
        if (a['replace_pending'] == true) pendingCsr = null;
        csrGiven.add(pendingCsr ??= 'csr-${++_csrs}');
        return pendingCsr;
      case 'getOpenVpnCertificateStatus':
        return {
          'status': certificateExpired
              ? 'expired'
              : certificate
              ? 'valid'
              : 'missing',
          if (certificate) 'not_after': farDate,
          'renewal_pending': false,
        };
      case 'getOpenVpnIdentityUse':
        return identityUse;
      case 'clearOpenVpnIdentity':
        identities.remove('$user/ovpn');
        certificate = false;
        pendingCsr = null;
        return null;
      case 'getOpenVpnRevocation':
        return revokedCertificate == user ? _revocation(user!) : null;
      case 'cleanRevokedOpenVpnIdentity':
        identities.remove('$user/ovpn');
        revokedCertificate = null;
        certificate = false;
        return {
          ..._revocation(user!),
          'identity_cleared': true,
          'tile_cleared': true,
          'marker_cleared': true,
        };
      case 'clearAccountIdentity':
        identities.removeWhere((name) => name.startsWith('$user/'));
        keys[user!] = renewedKey;
        amneziaKeys[user] = renewedAmneziaKey;
        profiles.clear();
        certificate = false;
        pendingCsr = null;
        devices.remove(user);
        show({'status': 'idle'});
        return null;

      // The prepared profiles.
      case 'cacheWireGuardProfile' || 'cacheAmneziaProfile':
        profiles.add(
          _profile({...a, 'amnezia': method == 'cacheAmneziaProfile'}),
        );
        return null;
      case 'hasCachedProfile':
        return profiles.contains(_profile(a));
      case 'discardPreparedProfile':
        profiles.remove(_profile(a));
        return null;
      case 'readPreparedTarget':
        final device = devices[activeAccount];
        final kept = profiles
            .where((name) => name.startsWith('$activeAccount/$device/'))
            .firstOrNull;
        if (kept == null) return null;
        final location = kept.split('/')[2];
        return {
          'account_id': activeAccount,
          'device_id': device,
          'location_id': location,
          'location_name': location,
        };
      case 'stealthStatus':
        return stealth[a['device_id']];
      case 'storageImportStealthEntries':
        final status = <String, Object>{
          'refresh_after': 4070908800000,
          'valid_until': 4070908800000,
          'fingerprint': '0123456789abcdef',
        };
        stealth[a['device_id'] as String] = {
          ...status,
          'location_id': a['location_id'] as String,
          'destination': a['destination'] as String,
        };
        return status;
      case 'storageClearStealthEntries':
        stealth.clear();
        return null;

      // The tunnel.
      case 'connectWireGuard' ||
          'connectPreparedProfile' ||
          'connectCachedWireGuard':
        if (onlyStealthPasses &&
            (!const {'automatic', 'stealth'}.contains(a['preference']) ||
                stealth[a['device_id']]?['location_id'] != a['location_id'])) {
          _refuse('wireguard_handshake_timeout');
        }
        tilePlace = a['location_id'] as String;
        show({
          ...connectedAt(
            a['location_id'] as String,
            a['preference'] == 'amneziawg' ? 'amneziawg' : 'wireguard',
          ),
          if (a['transport'] == 'stealth') 'transport': 'stealth',
        });
        return null;
      case 'connectAmneziaWg':
        tilePlace = a['location_id'] as String;
        show(connectedAt(a['location_id'] as String, 'amneziawg'));
        return null;
      case 'connectOpenVpn':
        // The certificate is that of a key replaced since.
        if (app.server.certified != pendingCsr) {
          _refuse('openvpn_certificate_identity_mismatch');
        }
        identityUse++;
        certificate = true;
        certificateExpired = false;
        pendingCsr = null;
        tilePlace = a['location_id'] as String;
        show(connectedAt(a['location_id'] as String, 'openvpn'));
        return null;
      case 'disconnect' || 'disconnectByUser':
        show({'status': 'idle'});
        return null;

      // The choices.
      case 'storageReadThemeMode' ||
          'storageReadLocale' ||
          'storageReadProtocol' ||
          'storageReadLocation' ||
          'storageReadReviewPrompt' ||
          'storageReadFavoriteLocations' ||
          'storageReadExcludedApps':
        return choices[method.substring('storageRead'.length)];
      case 'storageWriteThemeMode' ||
          'storageWriteLocale' ||
          'storageWriteProtocol' ||
          'storageWriteLocation' ||
          'storageWriteReviewPrompt' ||
          'storageWriteFavoriteLocations' ||
          'storageWriteExcludedApps':
        choices[method.substring('storageWrite'.length)] = a['value'];
        return null;
      case 'storageReadAutomaticDiagnostics':
        return choices['Diagnostics'] == user;
      case 'storageWriteAutomaticDiagnostics':
        choices['Diagnostics'] = a['value'] == true ? user : null;
        return null;
      case 'storageReadVerificationNeeded':
        return verificationNeeded[user];
      case 'storageWriteVerificationNeeded':
        verificationNeeded[user!] = a['value'] as bool;
        return null;
    }
    throw MissingPluginException(method);
  }

  Object? _googleCall(String method, Map<Object?, Object?> a) {
    switch (method) {
      case 'getCapabilities':
        return {'supported': true};
      case 'signIn':
        return {'requestId': a['requestId'], 'idToken': 'google-id-token'};
      case 'cancelSignIn' || 'clearCredentialState':
        return null;
      case 'readPendingAuthentication':
        return googleTicket;
      case 'writePendingAuthentication':
        googleTicket = a['payload'] as String;
        return null;
      case 'clearPendingAuthentication':
        googleTicket = null;
        return null;
    }
    throw MissingPluginException(method);
  }

  Object? _billingCall(String method, Map<Object?, Object?> a) {
    switch (method) {
      case 'queryPremiumPlans':
        return [
          {
            'productId': 'premium',
            'basePlanId': 'monthly',
            'offerId': null,
            'offerToken': 'offer-monthly',
            'formattedPrice': '1,99 €',
            'currencyCode': 'EUR',
            'billingPeriod': 'P1M',
            'priceAmountMicros': 1990000,
          },
        ];
      case 'queryOwnedPurchases':
        return owned;
      case 'launchSubscription':
        buy(a['obfuscatedAccountId'] as String);
        return null;
      case 'invalidateAccount' || 'openSubscriptionManagement':
        return null;
    }
    throw MissingPluginException(method);
  }
}

class _Device {
  _Device(this.id, this.user, this.location);
  final String id, user;
  String location;
  final profiles = <String>{};
}

/// The API: its accounts, their sessions and devices.
class Server extends ApiHttpTransport {
  Server(this.app);
  final WholeApp app;

  /// Open sessions: token to account.
  final live = <String, String>{};

  /// Every session opened here.
  final _tokens = <String, String>{};
  final registered = <String>{account};
  final subscribed = <String>{guest, account};
  final verified = <String>{account};
  final emails = <String, String>{};
  final credentials = <String, String>{guestSecret: guest};
  final _devices = <String, _Device>{};
  final adBlocking = <String, bool>{};
  final smartDns = <String, Map<String, Object?>>{};
  final purchases = <String, String>{};
  final moves = <String, Map<String, Object?>>{};
  int opened = 0, moved = 0, enrolled = 0, mails = 0;
  bool stealthOffered = false;

  /// Nothing arrives here.
  bool unreachable = false;

  /// Refuses every request to one of these routes, whatever is asked.
  final refusing = <String, String>{};

  /// Routes this network leads to over IPv6 only.
  final withoutIpv4 = <String>{};

  /// Routes whose answers never arrive, though the server did as asked.
  final losing = <String>{};

  /// Keys it accepts for no device any more.
  final revokedKeys = <String>{};

  /// The changes asked for that it made, or found already made.
  final accepted = <String>[];

  /// Routes whose requests arrive, and wait here for their answer.
  final held = <String, Completer<void>>{};

  /// Called as a request of these routes arrives.
  final onArrival = <String, void Function()>{};

  /// How long each of these routes takes to answer.
  final latency = <String, Duration>{};

  /// The certificate request answered last, and those whose certificate is
  /// over: another key has to ask.
  String? certified;
  final expiredCsr = <String>{};

  /// Google: what a verified identity leads to.
  String googleOutcome = 'authenticated';
  String googlePurpose = 'authenticate';
  bool googleLinked = false;

  /// The credential each session was opened with. One of these never registers
  /// another device: the server binds a guest credential to its first one.
  final _openedWith = <String, String>{};
  final bound = <String>{};

  Map<String, Object?> openSession(
    String user, {
    String expiresAt = farDate,
    String? credential,
  }) {
    final token = 'access-${++opened}';
    live[token] = _tokens[token] = user;
    if (credential != null) _openedWith[token] = credential;
    return {'access_token': token, 'expires_at': expiresAt};
  }

  String describe(String token) =>
      '${_tokens[token]}${live.containsKey(token) ? '' : ', closed'}';

  String? ownerOf(String? credential) =>
      credential == null ? null : credentials[credential] ?? 'nobody yet';

  void enroll(
    String user, {
    String id = 'device-a',
    String location = 'frankfurt-01',
    Set<String> profiles = const {'wireguard'},
  }) => _devices[id] = _Device(id, user, location)..profiles.addAll(profiles);

  /// The device is removed from another one.
  void forget(String id) => _devices.remove(id);

  /// The device of [user] is moving to Paris, and the phone knows it: it does
  /// not know yet that this move is over, once it is [ended].
  void beginMove(String user, {bool ended = false}) {
    final move = moves['move-${++moved}'] = <String, Object?>{
      'migration_id': 'move-$moved',
      'device_id': 'device-a',
      'source_location_id': 'frankfurt-01',
      'target_location_id': 'paris-01',
      'status': ended ? 'ready' : 'draining',
      if (!ended) 'retry_after_seconds': 1,
    };
    if (ended) _devices['device-a']!.location = 'paris-01';
    app.phone.moves['$user/device-a'] = jsonEncode(move);
  }

  /// What the server would answer about its accounts from now on.
  Map<String, Object?> get records => {
    'open sessions': [for (final user in live.values) user]..sort(),
    'registered': registered.toList()..sort(),
    'devices': [
      for (final device in _devices.values)
        '${device.user}/${device.id}@${device.location}'
            '${device.profiles.toList()..sort()}',
    ],
    'moves under way': [
      for (final move in moves.values)
        if (move['status'] != 'ready') move['migration_id'],
    ],
    'ad blocking': '$adBlocking',
    'smart dns': '$smartDns',
    'purchases': '$purchases',
    'verified': verified.toList()..sort(),
  };

  ApiHttpResponse answer(
    int status, [
    Object? body,
    Map<String, String> headers = const {},
  ]) => ApiHttpResponse(
    statusCode: status,
    headers: {'cache-control': 'no-store', ...headers},
    body: body == null ? '' : jsonEncode(body),
  );

  ApiHttpResponse refusal(int status, String code, {int? after}) => answer(
    status,
    {'error': code},
    {if (after != null) 'retry-after': '$after'},
  );

  static final _fixed = RegExp(r'^[a-z0-9]+(?:-[a-z0-9]+)*$');
  static const _names = {'device-a', 'device-b'};

  static String routeOf(ApiHttpRequest request) {
    final parts = request.uri.pathSegments.toList();
    for (var i = 1; i < parts.length; i++) {
      if ((parts[i - 1] == 'devices' ||
              parts[i - 1] == 'location-migrations') ||
          _names.contains(parts[i]) ||
          !_fixed.hasMatch(parts[i])) {
        parts[i] = ':id';
      }
    }
    return '${request.method} ${parts.join('/')}';
  }

  @override
  Future<ApiHttpResponse> send(ApiHttpRequest request) async {
    await Future<void>.delayed(Duration.zero);
    final route = routeOf(request);
    final failure = app._refused('api:$route');
    if (unreachable || withoutIpv4.contains(route)) {
      throw const ApiNetworkException(stage: 'connect');
    }
    if (failure != null && failure is! LostAnswer) {
      // A refusal takes as long as an answer.
      if (latency[route] case final wait?) await Future<void>.delayed(wait);
      if (failure is ApiHttpResponse) {
        if (route == 'GET v1/devices') {
          app.deviceReadStatuses.add(failure.statusCode);
        }
        return failure;
      }
      throw failure;
    }
    onArrival[route]?.call();
    await held[route]?.future;
    if (latency[route] case final wait?) await Future<void>.delayed(wait);
    if (refusing[route] case final code?) return refusal(409, code);
    final done = _handle(route, request);
    if (route == 'GET v1/devices') app.deviceReadStatuses.add(done.statusCode);
    if (done.statusCode < 300 && request.method != 'GET') accepted.add(route);
    if (failure == null && !losing.contains(route)) return done;
    throw const ApiNetworkException(stage: 'http');
  }

  ApiHttpResponse _handle(String route, ApiHttpRequest request) {
    final body = request.body == null
        ? const <String, dynamic>{}
        : jsonDecode(request.body!) as Map<String, dynamic>;
    final segments = request.uri.pathSegments;
    final bearer = request.headers['authorization']?.substring(7);
    switch (route) {
      case 'GET v1/locations':
        return answer(200, {
          'locations': [
            for (final (id, city, code) in const [
              ('frankfurt-01', 'Frankfurt', 'DE'),
              ('paris-01', 'Paris', 'FR'),
            ])
              {
                'id': id,
                'city': city,
                'country_code': code,
                'display_name': '$city 1',
                'supported_protocols': ['wireguard', 'openvpn', 'amneziawg'],
                'protocol_capabilities': {
                  'amneziawg': {
                    'protocol_versions': ['3.1'],
                    'supported_ip_families': ['ipv4'],
                  },
                },
              },
          ],
        });
      case 'POST v1/auth/login':
        return answer(201, openSession(account));
      case 'POST v1/auth/register':
        registered.add('account-c');
        emails['account-c'] = body['email'] as String;
        return answer(201, {
          ...openSession('account-c'),
          'verification_email_sent': true,
        });
      case 'POST v1/auth/logout':
        live.remove(bearer);
        return answer(204);
      case 'POST v1/auth/guest':
        final secret = body['guest_credential'] as String;
        final user = credentials[secret] ??= 'guest-${credentials.length + 1}';
        return answer(201, {
          ...openSession(user, credential: secret),
          'user_id': user,
          'identity_kind': 'guest',
        });
      case 'POST v1/auth/guest/google-play/restore':
        final secret = body['guest_credential'] as String;
        final user = purchases[body['purchase_token']] ?? guest;
        if ((credentials[secret] ?? user) != user) {
          return refusal(409, 'guest_credential_conflict');
        }
        credentials[secret] = user;
        subscribed.add(user);
        return answer(201, {
          ...openSession(user, credential: secret),
          'user_id': user,
          'identity_kind': 'guest',
          'purchase_status': 'verified',
          'subscription': _subscription(user),
        });
      case 'POST v1/auth/password/reset/request':
        mails++;
        return answer(202);
      case 'POST v1/auth/password/reset/confirm':
        return answer(204);
      case 'POST v1/auth/email/verify':
        verified.addAll(registered);
        return answer(200, {'email_verified': true});
      case 'POST v1/auth/browser/context':
        return answer(200, {
          'browser_context_token': 'browser-context',
          'auth_generation': 1,
          'expires_at': farDate,
        });
      case 'POST v1/auth/google/challenge':
        googlePurpose = body['purpose'] as String;
        return answer(201, {
          'challenge_id': 'challenge-1',
          'nonce': 'nonce-1',
          'context_token': 'google-ticket-1',
          'expires_at': farDate,
        });
      case 'POST v1/auth/google/verify':
        googleLinked = googleOutcome == 'authenticated';
        return googleLinked
            ? answer(201, {'status': 'authenticated', ...openSession(account)})
            : answer(200, {
                'status': googleOutcome,
                'context_token': 'google-ticket-2',
                'expires_at': farDate,
              });
      case 'GET v1/auth/google/context':
        return answer(200, {
          'status': googleOutcome,
          'purpose': googlePurpose,
          'expires_at': farDate,
          'email': 'b@example.test',
        });
      case 'POST v1/auth/google/register' ||
          'POST v1/auth/google/link' ||
          'POST v1/auth/google/link/email/confirm':
        final user = route.endsWith('register') ? 'account-c' : account;
        registered.add(user);
        googleLinked = true;
        return answer(201, {'status': 'authenticated', ...openSession(user)});
      case 'POST v1/auth/google/link/email/request':
        mails++;
        return answer(202);
      case 'POST v1/auth/google/cancel':
        return answer(204);
      case 'POST v1/auth/google/claim':
        registered.add(guest);
        googleLinked = true;
        return answer(200, {
          'status': 'authenticated',
          'user_id': guest,
          'identity_kind': 'registered',
          'email_verified': true,
        });
    }
    final user = live[bearer];
    if (user == null) return refusal(401, 'unauthorized');
    final id = segments.length > 2 && segments[1] == 'devices'
        ? segments[2]
        : null;
    final device = _devices[id];
    if (id != null && device?.user != user) return refusal(404, 'not_found');
    if (revokedKeys.contains(body['public_key'])) {
      return refusal(409, 'device_identity_revoked');
    }
    switch (route) {
      case 'GET v1/me':
        return answer(200, _profile(user));
      case 'POST v1/auth/email/resend':
        mails++;
        return answer(204);
      case 'POST v1/auth/guest/claim':
        registered.add(user);
        verified.add(user);
        emails[user] = body['email'] as String;
        return answer(200, {
          'user_id': user,
          'identity_kind': 'registered',
          'email_verified': true,
          'verification_email_sent': false,
        });
      case 'GET v1/devices':
        return answer(200, {
          'limit': 5,
          'devices': [
            for (final device in _devices.values)
              if (device.user == user)
                {
                  'device_id': device.id,
                  'name': 'FuzeVPN Android',
                  'location': {
                    'id': device.location,
                    'city': device.location,
                    'country_code': 'DE',
                    'display_name': device.location,
                  },
                  'created_at': '2026-01-01T00:00:00Z',
                  'profiles': [
                    for (final protocol in device.profiles)
                      {'protocol': protocol, 'status': 'active'},
                  ],
                },
          ],
        });
      case 'POST v1/devices':
        final location = body['location_id'] as String;
        final known = _devices.values
            .where((device) => device.user == user)
            .firstOrNull;
        if (known != null &&
            known.location != location &&
            known.profiles.contains('openvpn')) {
          return refusal(409, 'location_migration_required');
        }
        if (known == null && bound.contains(_openedWith[bearer])) {
          return refusal(409, 'account_login_required');
        }
        final amnezia = body['protocol'] == 'amneziawg';
        final target = known ?? _enrolled(user, location);
        target
          ..location = location
          ..profiles.add(amnezia ? 'amneziawg' : 'wireguard');
        return answer(201, amnezia ? _amnezia(target) : _wireGuard(target));
      case 'DELETE v1/devices/:id':
        _devices.remove(id);
        return answer(204);
      case 'GET v1/devices/:id/profiles':
        return answer(200, {
          'device_id': id,
          'profiles': [
            for (final protocol in device!.profiles)
              {'protocol': protocol, 'status': 'active'},
          ],
        });
      case 'POST v1/devices/:id/profiles/wireguard':
        device!.profiles.add('wireguard');
        return answer(201, _wireGuard(device));
      case 'POST v1/devices/:id/profiles/openvpn' ||
          'POST v1/devices/:id/profiles/openvpn/renew':
        final csr = body['csr_pem'] as String;
        if (expiredCsr.contains(csr)) {
          return refusal(409, 'openvpn_renewal_expired');
        }
        if (route.endsWith('/renew') && !device!.profiles.contains('openvpn')) {
          return refusal(404, 'profile_not_found');
        }
        certified = csr;
        device!.profiles.add('openvpn');
        return answer(201, _openVpn(device));
      case 'DELETE v1/devices/:id/profiles/openvpn':
        device!.profiles.remove('openvpn');
        return answer(204);
      case 'POST v1/devices/:id/profiles/amneziawg':
        device!.profiles.add('amneziawg');
        return answer(201, _amnezia(device));
      case 'GET v1/devices/:id/profiles/amneziawg':
        return device!.profiles.contains('amneziawg')
            ? answer(200, _amnezia(device))
            : refusal(404, 'not_found');
      case 'DELETE v1/devices/:id/profiles/amneziawg':
        device!.profiles.remove('amneziawg');
        // A device goes with its last profile.
        if (device.profiles.isEmpty) _devices.remove(id);
        return answer(204);
      case 'POST v1/devices/:id/stealth':
        return answer(200, _stealthEntries(id!));
      case 'POST v1/devices/:id/location-migrations':
        final target = body['location_id'] as String;
        final move = moves.values
            .where((move) => move['status'] != 'ready')
            .where((move) => move['device_id'] == id)
            .firstOrNull;
        if (move != null) return answer(202, move);
        final started = <String, Object?>{
          'migration_id': 'move-${++moved}',
          'device_id': id,
          'source_location_id': device!.location,
          'target_location_id': target,
          'status': 'draining',
          'retry_after_seconds': 1,
        };
        moves['move-$moved'] = started;
        return answer(202, started);
      case 'GET v1/devices/:id/location-migrations/:id':
        final move = moves[segments[4]]!..['status'] = 'ready';
        device!.location = move['target_location_id'] as String;
        return answer(200, move);
      case 'GET v1/billing/subscription':
        return answer(200, _subscription(user));
      case 'GET v1/billing/providers/google-play/purchase-context':
        return answer(200, {
          'obfuscated_account_id': 'owner-$user',
          'purchase_allowed': !subscribed.contains(user),
        });
      case 'POST v1/billing/providers/google-play/purchases/verify':
        purchases[body['purchase_token'] as String] = user;
        subscribed.add(user);
        return answer(200, {
          'purchase_status': 'verified',
          'subscription': _subscription(user),
        });
      case 'GET v1/me/dns-filter' || 'PUT v1/me/dns-filter':
        if (request.method == 'PUT') {
          adBlocking[user] = body['ad_blocking'] as bool;
        }
        return answer(200, {
          'ad_blocking': adBlocking[user] ?? false,
          'available': true,
        });
      case 'GET v1/me/smartdns' ||
          'PUT v1/me/smartdns/node' ||
          'PUT v1/me/smartdns/ip' ||
          'DELETE v1/me/smartdns/ip':
        final saved = smartDns[user] ??= {'choice': 'default', 'ip': null};
        if (route.endsWith('/node')) saved['choice'] = body['node'];
        if (route.endsWith('/ip')) {
          saved['ip'] = request.method == 'PUT' ? '81.2.69.160' : null;
          saved['changes'] = (saved['changes'] as int? ?? 0) + 1;
        }
        return answer(200, _smartDns(saved));
      case 'GET v1/me/stealth':
        return answer(200, {
          'available': stealthOffered,
          if (stealthOffered) ...{
            'location_ids': ['frankfurt-01', 'paris-01'],
            'transports': ['vless-reality-raw'],
            'engine': {'name': 'xray-core', 'min_version': '26.1.0'},
          },
        });
    }
    throw StateError('Unknown route: $route');
  }

  _Device _enrolled(String user, String location) {
    final id = 'device-${++enrolled}';
    return _devices[id] = _Device(id, user, location);
  }

  Map<String, Object?> _profile(String user) => registered.contains(user)
      ? {
          'user_id': user,
          'identity_kind': 'registered',
          'profile_redacted': false,
          'can_manage_account': true,
          'can_claim_account': false,
          'can_use_vpn': subscribed.contains(user),
          'email': emails[user] ?? '$user@example.test',
          'first_name': '',
          'last_name': '',
          'country_code': 'FR',
          'email_verified': verified.contains(user),
          'auth_methods': ['password', if (googleLinked) 'google'],
          'has_password': true,
        }
      : {
          'user_id': user,
          'identity_kind': 'guest',
          'profile_redacted': true,
          'can_manage_account': false,
          'can_claim_account': true,
          'can_use_vpn': subscribed.contains(user),
        };

  Map<String, Object?> _subscription(String user) => subscribed.contains(user)
      ? {
          'status': 'active',
          'has_access': true,
          'provider': 'google_play',
          'expires_at': farDate,
        }
      : {'status': 'inactive', 'has_access': false};

  static String _host(String location) =>
      location == 'paris-01' ? '192.0.2.20' : '192.0.2.10';

  Map<String, Object?> _wireGuard(_Device device) => {
    'device_id': device.id,
    'address': '10.8.0.2/32',
    'dns': ['1.1.1.1'],
    'server_public_key': serverKey,
    'endpoint': '${_host(device.location)}:51820',
    'allowed_ips': ['0.0.0.0/0'],
  };

  Map<String, Object?> _amnezia(_Device device) => {
    ...readyProfile(),
    'device_id': device.id,
    'location_id': device.location,
    'endpoint': '${_host(device.location)}:51821',
  };

  Map<String, Object?> _openVpn(_Device device) => {
    'device_id': device.id,
    'protocol': 'openvpn',
    'certificate_pem': 'certificate',
    'ca_certificate_pem': 'ca',
    'tls_crypt_v2_client_key': 'tls-crypt',
    'endpoint': _host(device.location),
    'dns': ['1.1.1.1'],
    'address': '10.20.0.2/32',
    'allowed_ips': ['0.0.0.0/0'],
    'server_name': '${device.location}.openvpn.example.test',
    'remote_cert_tls_server': true,
    'ciphers': ['AES-256-GCM', 'CHACHA20-POLY1305'],
    'not_after': farDate,
  };

  Map<String, Object?> _smartDns(Map<String, Object?> saved) {
    const london = {
      'node_id': 'london-01',
      'display_name': 'London',
      'country_code': 'GB',
    };
    return {
      'available': true,
      'eligible': true,
      'dns_servers': ['51.15.0.10'],
      'ip': saved['ip'],
      'current_ip': '81.2.69.160',
      'current_ip_family': 'ipv4',
      'current_ip_matches': saved['ip'] != null,
      'changes_left': 3,
      'choice': saved['choice'],
      'effective_node': london,
      'fallback': false,
      'default_node': london,
      'nodes': [london],
      'services': [
        {'name': 'Example'},
      ],
    };
  }

  Map<String, Object?> _stealthEntries(String device) => {
    'device_id': device,
    'wireguard': {'persistent_keepalive': 25},
    'entries': [
      {
        'entry_id': 'ent_1',
        'address': '203.0.113.24',
        'port': 443,
        'transports': [
          {
            'type': 'vless-reality-raw',
            'uuid': '3f9a0c4e-5b1d-4e2a-9c7b-0d1e2f3a4b5c',
            'server_name': 'www.example.test',
            'public_key': 'Q2hhbmdlTWVDaGFuZ2VNZUNoYW5nZU1lQ2hhbmdlTWU',
            'short_id': '0a1b2c3d',
            'fingerprint': 'chrome',
          },
        ],
      },
    ],
    'policy': {'max_parallel_connections': 1, 'order': 'as_listed'},
    'refresh_after': farDate,
    'valid_until': farDate,
  };
}
