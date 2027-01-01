// One request to the storage or to the API is refused for a moment, in
// everything the app does: each request of each flow below, in turn. That
// refusal is never the end of anything.
//
// - Refused by the storage, or by the API with a name or a delay that says it
//   passes, once or twice in a row, the same request is made again after the
//   delay asked for: the user sees nothing of it unless rotating access
//   and two refusals exhaust the three sends of a single device read.
// - Refused otherwise, or lost, the user is told, and doing the same thing once
//   more ends as if nothing had happened.
//
// [_unplayed] names what no flow here asks for: a request added to the app
// later belongs to a flow.
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/core/api_client.dart';
import 'package:fuzevpn_android/core/storage_retry.dart';
import 'package:fuzevpn_android/google_auth_controller.dart';

import 'support/whole_app_rig.dart';

/// What the user does, from what the phone and the server hold.
class _Flow {
  const _Flow(
    this.name, {
    this.given,
    this.opened = true,
    this.before,
    required this.act,
    this.retry,
    required this.reaches,
    this.holds,
    this.without = const {},
    this.joins,
    this.quiet = false,
  });
  final String name;
  final void Function(WholeApp app)? given;

  /// The app is open before the first request that may be refused.
  final bool opened;

  /// What happens to the open app just before.
  final void Function(WholeApp app)? before;
  final Future<void> Function(WholeApp app) act;

  /// What the user does once more after a failure, if not the same.
  final Future<void> Function(WholeApp app)? retry;

  /// What this flow obtains.
  final bool Function(WholeApp app) reaches;

  /// What stays true once the user obtained it, even done in several times.
  final bool Function(WholeApp app)? holds;

  /// Requests it goes on without, refused: nobody waits for them here.
  final Set<String> without;

  /// The request another work of the app has made, and that this one joins:
  /// refused or lost once, whatever for, this one makes its own.
  final String? joins;

  /// The user taps while the app still prepares what the tap needs.
  bool get takesOver => act == _openAndConnect || joins != null;

  /// The app did it by itself, and tries again by itself.
  final bool quiet;

  Future<void> again(WholeApp app) {
    final controller = app.controller;
    // The page of an account not restored yet, and the card of a move that
    // waits, offer nothing else.
    if (controller.hasPendingAccountRestoration) {
      return controller.retryAccountRestoration();
    }
    if (controller.locationMigration?.status.isPending == true) {
      return controller.resumeLocationMigration();
    }
    return (retry ?? act)(app);
  }
}

Location _place(WholeApp app, String id) =>
    app.controller.locations.firstWhere((place) => place.id == id);

void _guest(WholeApp app) => app.phone.keepGuest();
void _account(WholeApp app) => app.phone.keepAccount();

/// The server ended the access held, and nothing is prepared any more.
void _endSessions(WholeApp app) {
  app.server.live.clear();
  app.phone.profiles.clear();
}

Future<void> _open(WholeApp app) => app.controller.initialize();

Future<void> _connect(WholeApp app) async {
  // Its button waits for a location.
  for (var waited = 0; waited < 20; waited++) {
    if (app.controller.selectedLocation != null) break;
    await Future<void>.delayed(const Duration(seconds: 1));
  }
  await app.controller.connect();
}

/// Connects as soon as the app is open, before anything is prepared.
Future<void> _openAndConnect(WholeApp app) async {
  await _open(app);
  await _connect(app);
}

/// Connects while the session requested ahead has no answer yet.
Future<void> _connectDuringRenewal(WholeApp app) async {
  final opening = _open(app);
  for (var waited = 0; waited < 2000; waited++) {
    if (app.asked.contains('api:$_opensGuest')) break;
    await Future<void>.delayed(const Duration(milliseconds: 5));
  }
  await Future<void>.delayed(const Duration(milliseconds: 100));
  await Future.wait([opening, _connect(app)]);
}

/// The connection is refused with the old key, and the user agrees.
Future<void> _renewAmneziaKey(WholeApp app) async {
  if (!app.controller.amneziaRenewalRequired) await _connect(app);
  if (app.controller.isConnected) return;
  await app.controller.confirmAmneziaRenewal();
}

bool _connected(WholeApp app) => app.controller.isConnected;
bool _signedIn(WholeApp app) => app.controller.canShowHome;
bool _reachedParis(WholeApp app) =>
    app.controller.isConnected &&
    app.controller.tunnelState.locationId == 'paris-01';

/// The Google button, up to [step]: it goes on with an attempt still open.
Future<GoogleAuthController> _google(
  WholeApp app, [
  GoogleAuthStep? step,
  GoogleAuthPurpose purpose = GoogleAuthPurpose.authenticate,
]) async {
  final google = app.controller.googleAuth;
  if (google.state.step == step) return google;
  if (google.canResume) {
    await google.resume();
  } else {
    if (google.hasPendingIntent) await google.cancel();
    await google.begin(purpose);
  }
  return google;
}

const _registration = RegisterAccountRequest(
  email: 'c@example.test',
  password: 'a long password',
  firstName: 'C',
  lastName: 'C',
  phone: '+33600000000',
  addressLine1: '1 rue',
  postalCode: '75001',
  city: 'Paris',
  countryCode: 'FR',
  termsAccepted: true,
  privacyAccepted: true,
);

final _flows = <_Flow>[
  _Flow(
    'opens on a guest behind a tunnel',
    given: (app) {
      _guest(app);
      app.phone.tunnel = app.phone.connectedAt('frankfurt-01', 'wireguard');
    },
    opened: false,
    act: _open,
    reaches: (app) => _signedIn(app) && _connected(app),
  ),
  _Flow(
    'opens on an account and its choices',
    given: (app) {
      _account(app);
      app.phone.choices.addAll({
        'ThemeMode': 'dark',
        'Locale': 'fr',
        'Protocol': 'openvpn',
        'Location': 'paris-01',
        'FavoriteLocations': ['paris-01'],
        'ExcludedApps': ['org.example.bank'],
        'Diagnostics': account,
      });
    },
    opened: false,
    act: _open,
    reaches: (app) =>
        app.controller.themeMode == ThemeMode.dark &&
        app.controller.selectedLocation?.id == 'paris-01' &&
        app.controller.protocolPreference == ProtocolPreference.openVpn &&
        app.controller.automaticDiagnostics,
  ),
  _Flow(
    'opens on an account whose access is over',
    given: (app) => app.phone.keepAccount(expiresAt: pastDate),
    opened: false,
    act: _open,
    reaches: _signedIn,
  ),
  _Flow(
    'opens on a guest whose session is over',
    given: (app) => app.phone.keepGuest(expiresAt: pastDate),
    opened: false,
    act: _open,
    reaches: _signedIn,
  ),
  _Flow(
    'opens on a guest whose session is lost',
    given: (app) {
      _guest(app);
      app.phone.sessions.clear();
      app.phone.activeAccount = null;
    },
    opened: false,
    act: _open,
    reaches: _signedIn,
  ),
  _Flow(
    'opens on a guest whose session ends in a week',
    given: (app) =>
        app.phone.keepGuest(expiresAt: dateIn(const Duration(days: 7))),
    opened: false,
    act: _open,
    reaches: (app) => app.asked.contains('api:$_opensGuest'),
  ),
  _Flow(
    'opens on a guest who has no access any more',
    given: (app) {
      app.phone.keepGuest(device: false);
      app.server.subscribed.clear();
    },
    opened: false,
    act: _open,
    reaches: (app) => _signedIn(app) && !app.controller.profile!.canUseVpn,
  ),
  _Flow(
    'opens on a guest whose session the server ended',
    given: (app) {
      _guest(app);
      app.server.live.clear();
    },
    opened: false,
    act: _open,
    reaches: _signedIn,
  ),
  _Flow(
    'opens on a sign-in never finished, whose session is over',
    given: (app) {
      app.phone
        ..guestCredential = guestSecret
        ..guestAutoResume = true
        ..pendingSession = jsonEncode(
          app.server.openSession(account, expiresAt: pastDate),
        );
    },
    opened: false,
    act: _open,
    reaches: (app) => !app.controller.isSignedIn && !app.phone.guestAutoResume,
    quiet: true,
  ),
  _Flow(
    'opens on an account whose session is not renewed',
    given: (app) {
      _account(app);
      app.phone.renewable.clear();
    },
    opened: false,
    act: _open,
    reaches: _signedIn,
  ),
  _Flow(
    'opens after a change of location that ended meanwhile',
    given: (app) {
      app.phone.keepAccount(profiles: {'openvpn'});
      app.server.beginMove(account, ended: true);
    },
    opened: false,
    act: _open,
    reaches: (app) => _signedIn(app) && app.phone.moves.isEmpty,
  ),
  _Flow(
    'opens on a change of location that cannot be read',
    given: (app) {
      _account(app);
      app.phone.moves['$account/device-a'] = '{}';
    },
    opened: false,
    act: _open,
    reaches: (app) => _signedIn(app) && app.phone.moves.isEmpty,
  ),
  _Flow(
    'opens on a device record lost for good',
    given: (app) {
      _account(app);
      app.phone.lost.add('storageReadCurrentDevice');
    },
    opened: false,
    act: _open,
    reaches: (app) => app.asked.contains('phone:storageClearCurrentDevice'),
  ),
  _Flow(
    'opens on an AmneziaWG profile removed elsewhere',
    given: (app) {
      _account(app);
      app.phone
        ..amneziaEngine = true
        ..identities.add('$account/awg')
        ..profiles.add('$account/device-a/frankfurt-01/awg');
      app.server.refusing['POST v1/devices/:id/profiles/amneziawg'] =
          'capacity_unavailable';
    },
    opened: false,
    act: _open,
    reaches: (app) => !app.phone.profiles.any((name) => name.endsWith('/awg')),
  ),
  _Flow(
    'opens during a change of location',
    given: (app) {
      app.phone.keepAccount(profiles: {'openvpn'});
      app.server.beginMove(account);
    },
    opened: false,
    act: _open,
    reaches: (app) => _signedIn(app) && app.phone.moves.isEmpty,
  ),
  _Flow(
    'comes back to the app',
    given: _account,
    act: (app) async {
      app.controller.onAppPaused();
      await app.controller.onAppResumed();
    },
    reaches: _signedIn,
  ),
  _Flow(
    'comes back once the address is confirmed',
    given: (app) {
      _account(app);
      app.server.verified.clear();
      app.phone.verificationNeeded[account] = true;
    },
    before: (app) => app.server.verified.add(account),
    act: (app) async {
      app.controller.onAppPaused();
      await app.controller.onAppResumed();
    },
    reaches: (app) =>
        !app.controller.mayNeedEmailVerification &&
        app.phone.verificationNeeded[account] == false,
    quiet: true,
  ),
  _Flow(
    'signs in',
    act: (app) => app.controller.signIn(email: 'b@example.test', password: 'p'),
    reaches: _signedIn,
  ),
  _Flow(
    'registers',
    act: (app) => app.controller.register(_registration),
    reaches: _signedIn,
  ),
  _Flow(
    'signs in from a guest',
    given: _guest,
    act: (app) => app.controller.signIn(email: 'b@example.test', password: 'p'),
    reaches: (app) => app.controller.profile?.userId == account,
  ),
  _Flow(
    'signs out',
    given: _account,
    act: (app) => app.controller.signOut(),
    reaches: (app) => !app.controller.isSignedIn && app.server.live.isEmpty,
  ),
  _Flow(
    'signs out of a phone that cannot keep it',
    given: (app) {
      _account(app);
      app.phone.cannotLogOut = true;
    },
    act: (app) => app.controller.signOut(),
    reaches: (app) => !app.controller.isSignedIn && app.server.live.isEmpty,
  ),
  _Flow(
    'asks for a new password',
    act: (app) => app.controller.requestPasswordReset('b@example.test'),
    reaches: (app) => app.server.mails == 1,
  ),
  _Flow(
    'asks for the confirmation e-mail again',
    given: _account,
    act: (app) => app.controller.resendVerification(),
    reaches: (app) => app.server.mails == 1,
  ),
  _Flow(
    'chooses WireGuard and connects a new device',
    given: (app) => app.phone.keepGuest(device: false),
    opened: false,
    act: (app) async {
      await _open(app);
      await app.controller.selectProtocol(VpnProtocol.wireGuard);
      await _connect(app);
    },
    retry: _connect,
    reaches: _connected,
  ),
  _Flow('connects', given: _account, act: _connect, reaches: _connected),
  _Flow(
    'connects while its session is renewed ahead',
    given: (app) {
      app.phone.keepGuest(expiresAt: dateIn(const Duration(minutes: 1)));
      app.server.latency[_opensGuest] = const Duration(milliseconds: 300);
    },
    opened: false,
    act: _connectDuringRenewal,
    retry: _connect,
    reaches: _connected,
    joins: _opensGuest,
  ),
  _Flow(
    'is refused the VPN by Android',
    given: (app) {
      _account(app);
      app.phone.permission = false;
    },
    act: _connect,
    reaches: (app) => !_connected(app) && app.controller.notice != null,
  ),
  _Flow(
    'disconnects',
    given: (app) {
      _account(app);
      app.phone.tunnel = app.phone.connectedAt('frankfurt-01', 'wireguard');
    },
    act: (app) => app.controller.disconnect(userRequested: true),
    reaches: (app) => !_connected(app),
  ),
  _Flow(
    'connects without the Stealth entries it could have',
    given: (app) {
      _account(app);
      app.phone.stealthEngine = true;
      app.server.stealthOffered = true;
    },
    before: (app) => app.phone.stealth.clear(),
    act: _connect,
    reaches: _connected,
    without: {'api:GET v1/me/stealth', 'api:POST v1/devices/:id/stealth'},
  ),
  _Flow(
    'connects before its address is confirmed',
    given: (app) {
      _account(app);
      app.server.forget('device-a');
    },
    before: (app) => app.server
      ..verified.clear()
      ..refusing['POST v1/devices'] = 'email_verification_required',
    act: _connect,
    reaches: (app) => app.phone.verificationNeeded[account] == true,
  ),
  _Flow(
    'connects with AmneziaWG',
    given: (app) {
      _account(app);
      app.phone.amneziaEngine = true;
      app.phone.choices['Protocol'] = 'amneziawg';
    },
    act: _connect,
    reaches: _connected,
  ),
  _Flow(
    'connects with OpenVPN',
    given: (app) {
      _account(app);
      app.phone.choices['Protocol'] = 'openvpn';
    },
    act: _connect,
    reaches: _connected,
  ),
  _Flow(
    'connects with OpenVPN after its profile was removed elsewhere',
    given: (app) {
      _account(app);
      app.phone
        ..choices['Protocol'] = 'openvpn'
        ..identities.add('$account/ovpn')
        ..certificateExpired = true;
    },
    act: _connect,
    reaches: (app) => _connected(app) && app.phone.csrGiven.length == 2,
  ),
  _Flow(
    'connects with OpenVPN behind a request that is over',
    given: (app) {
      app.phone.keepAccount(profiles: {'wireguard', 'openvpn'});
      app.phone
        ..choices['Protocol'] = 'openvpn'
        ..identities.add('$account/ovpn')
        ..certificateExpired = true;
      app.server.expiredCsr.add('csr-1');
    },
    act: _connect,
    reaches: (app) => _connected(app) && app.phone.csrGiven.last == 'csr-2',
  ),
  _Flow(
    'connects with Stealth',
    given: (app) {
      _account(app);
      app.phone
        ..stealthEngine = true
        ..choices['Protocol'] = 'stealth';
      app.server.stealthOffered = true;
    },
    act: _connect,
    reaches: _connected,
  ),
  _Flow(
    'connects a new device with AmneziaWG',
    given: (app) {
      app.phone.keepGuest(device: false);
      app.phone
        ..amneziaEngine = true
        ..choices['Protocol'] = 'amneziawg';
    },
    opened: false,
    act: _openAndConnect,
    retry: _connect,
    reaches: _connected,
  ),
  _Flow(
    'connects a new device with OpenVPN',
    given: (app) {
      app.phone.keepAccount(profiles: null);
      app.phone.choices['Protocol'] = 'openvpn';
    },
    opened: false,
    act: _openAndConnect,
    retry: _connect,
    reaches: _connected,
  ),
  _Flow(
    'connects a new device with Stealth',
    given: (app) {
      app.phone.keepAccount(profiles: null);
      app.phone
        ..stealthEngine = true
        ..choices['Protocol'] = 'stealth';
      app.server.stealthOffered = true;
    },
    opened: false,
    act: _openAndConnect,
    retry: _connect,
    reaches: _connected,
  ),
  _Flow(
    'connects while the server is out of reach',
    given: (app) {
      _account(app);
      app.phone.profiles.add('$account/device-a/frankfurt-01/wg');
      app.server.unreachable = true;
    },
    opened: false,
    act: (app) async {
      await _open(app);
      await app.controller.connectOfflinePrepared();
    },
    retry: (app) => app.controller.connectOfflinePrepared(),
    reaches: _connected,
  ),
  _Flow(
    'opens on an account that no longer has the Stealth mode',
    given: (app) {
      _account(app);
      app.phone
        ..stealthEngine = true
        ..stealth['device-a'] = const {};
      app.server.refusing['GET v1/me/stealth'] = 'account_login_required';
    },
    opened: false,
    act: _open,
    reaches: (app) => app.phone.stealth.isEmpty,
  ),
  _Flow(
    'opens after this device was removed elsewhere',
    given: (app) {
      _account(app);
      app.phone.profiles.add('$account/device-a/frankfurt-01/wg');
      app.server.forget('device-a');
    },
    opened: false,
    act: _open,
    reaches: (app) => app.phone.profiles.isEmpty,
  ),
  _Flow(
    'opens on an AmneziaWG key whose device never got known here',
    given: (app) {
      app.phone.keepAccount(profiles: null);
      app.phone
        ..amneziaEngine = true
        ..identities.add('$account/awg');
      app.server.enroll(account, profiles: {'amneziawg'});
    },
    opened: false,
    act: _open,
    reaches: (app) => app.phone.devices.isEmpty && _signedIn(app),
  ),
  _Flow(
    'connects a guest whose session is being renewed',
    given: (app) =>
        app.phone.keepGuest(expiresAt: dateIn(const Duration(minutes: 1))),
    opened: false,
    act: _openAndConnect,
    retry: _connect,
    reaches: _connected,
  ),
  _Flow(
    'connects a device whose key was revoked',
    given: (app) {
      app.phone.keepAccount(profiles: null);
      app.server.revokedKeys.add(wireGuardKey);
    },
    opened: false,
    act: _openAndConnect,
    retry: _connect,
    reaches: _connected,
  ),
  _Flow(
    'connects a known device whose key was revoked',
    given: (app) {
      _account(app);
      app.server.revokedKeys.add(wireGuardKey);
    },
    opened: false,
    act: _openAndConnect,
    retry: _connect,
    reaches: _connected,
  ),
  _Flow(
    'connects a known device whose key was revoked meanwhile',
    given: _account,
    before: (app) {
      app.server.revokedKeys.add(wireGuardKey);
      app.phone.profiles.clear();
    },
    act: _connect,
    reaches: _connected,
  ),
  _Flow(
    'connects with WireGuard once both keys were revoked',
    given: (app) {
      app.phone.keepAccount(profiles: const {'amneziawg'});
      app.phone
        ..amneziaEngine = true
        ..identities.add('$account/awg')
        ..choices['Protocol'] = 'amneziawg';
      app.server.revokedKeys.addAll({wireGuardKey, amneziaKey});
    },
    act: (app) async {
      await _connect(app);
      await app.controller.selectProtocol(VpnProtocol.wireGuard);
      await _connect(app);
    },
    retry: _connect,
    reaches: _connected,
  ),
  _Flow(
    'renews a revoked AmneziaWG key',
    given: (app) {
      app.phone.keepAccount(profiles: const {'wireguard', 'amneziawg'});
      app.phone
        ..amneziaEngine = true
        ..identities.add('$account/awg')
        ..choices['Protocol'] = 'amneziawg';
      app.server.revokedKeys.add(amneziaKey);
    },
    act: _renewAmneziaKey,
    reaches: (app) =>
        _connected(app) && app.phone.amneziaKeys[account] == renewedAmneziaKey,
  ),
  _Flow(
    'renews the AmneziaWG key of a device removed elsewhere',
    given: (app) {
      app.phone.keepAccount(profiles: const {'amneziawg'});
      app.phone
        ..amneziaEngine = true
        ..identities.add('$account/awg')
        ..choices['Protocol'] = 'amneziawg';
      app.server.revokedKeys.add(amneziaKey);
    },
    before: (app) => app.server.forget('device-a'),
    act: _renewAmneziaKey,
    reaches: (app) =>
        _connected(app) && app.phone.devices[account] != 'device-a',
  ),
  _Flow(
    'connects with AmneziaWG after a removal that got no answer',
    given: (app) {
      app.phone.keepAccount(profiles: {'wireguard', 'amneziawg'});
      app.phone
        ..amneziaEngine = true
        ..identities.add('$account/awg')
        ..choices['Protocol'] = 'amneziawg';
      app.server.losing.add('DELETE v1/devices/:id/profiles/amneziawg');
    },
    act: (app) async {
      await app.controller.revokeAmneziaProfile();
      await _connect(app);
    },
    retry: _connect,
    reaches: (app) =>
        _connected(app) && app.phone.amneziaKeys[account] == renewedAmneziaKey,
  ),
  _Flow(
    'resets a revoked identity',
    given: _account,
    act: (app) => app.controller.resetRevokedIdentity(),
    reaches: (app) => app.phone.keys[account] == renewedKey,
  ),
  _Flow(
    'gives up a connection whose device the server then creates',
    given: (app) {
      _account(app);
      app.server.forget('device-a');
    },
    before: (app) => app.server
      ..latency['POST v1/devices'] = const Duration(seconds: 2)
      ..onArrival['POST v1/devices'] = () =>
          unawaited(app.controller.cancelConnectionAttempt()),
    act: _connect,
    retry: (app) async => app.server.onArrival.clear(),
    reaches: (app) =>
        !_connected(app) &&
        !const {null, 'device-a'}.contains(app.phone.devices[account]),
  ),
  _Flow(
    'connects once this device was removed elsewhere, with its key',
    given: _account,
    before: (app) {
      app.server
        ..forget('device-a')
        ..revokedKeys.add(wireGuardKey);
      app.phone.profiles.clear();
    },
    act: _connect,
    reaches: (app) =>
        _connected(app) &&
        app.phone.keys[account] == renewedKey &&
        app.asked.contains('phone:storageClearLocationMigration'),
  ),
  _Flow(
    'connects with WireGuard once removed elsewhere, with both keys',
    given: (app) {
      _account(app);
      app.phone
        ..amneziaEngine = true
        ..identities.add('$account/awg');
      // Refused as the app opens, this key waits for the user.
      app.server.revokedKeys.add(amneziaKey);
    },
    before: (app) {
      app.server
        ..forget('device-a')
        ..revokedKeys.add(wireGuardKey);
      app.phone.profiles.clear();
    },
    act: _connect,
    reaches: (app) =>
        _connected(app) &&
        app.phone.keys[account] == renewedKey &&
        app.phone.amneziaKeys[account] == amneziaKey,
  ),
  _Flow(
    'connects a device whose only revoked key is that of WireGuard',
    given: (app) {
      app.phone.keepAccount(profiles: const {'amneziawg'});
      app.phone
        ..amneziaEngine = true
        ..identities.add('$account/awg')
        ..choices['Protocol'] = 'wireguard';
      app.server.revokedKeys.add(wireGuardKey);
    },
    opened: false,
    act: _openAndConnect,
    retry: _connect,
    reaches: _connected,
  ),
  _Flow(
    'cleans an OpenVPN identity revoked elsewhere',
    given: (app) {
      _account(app);
      app.phone
        ..identities.add('$account/ovpn')
        ..revokedCertificate = account;
    },
    act: (app) => app.controller.retryOpenVpnRevocation(),
    reaches: (app) => app.controller.openVpnRevocation == null,
  ),
  _Flow(
    'connects a guest whose session the server ended',
    given: _guest,
    before: _endSessions,
    act: _connect,
    reaches: _connected,
  ),
  _Flow(
    'connects an account whose access the server ended',
    given: _account,
    before: _endSessions,
    act: _connect,
    reaches: _connected,
  ),
  _Flow(
    'connects a guest whose device was removed elsewhere',
    given: (app) {
      app.phone.keepGuest(device: false);
      app.phone.ownPurchase(guest);
      app.server.bound.add(guestSecret);
    },
    act: _connect,
    reaches: _connected,
  ),
  _Flow(
    'changes location while connected',
    given: (app) {
      _account(app);
      app.phone.tunnel = app.phone.connectedAt('frankfurt-01', 'wireguard');
    },
    act: (app) =>
        app.controller.changeLocationAndConnect(_place(app, 'paris-01')),
    reaches: _reachedParis,
  ),
  _Flow(
    'is refused a change of location',
    given: (app) {
      _account(app);
      app.phone.tunnel = app.phone.connectedAt('frankfurt-01', 'wireguard');
      app.server.refusing['POST v1/devices'] = 'device_conflict';
    },
    act: (app) =>
        app.controller.changeLocationAndConnect(_place(app, 'paris-01')),
    reaches: (app) => app.phone.tilePlace == 'frankfurt-01',
  ),
  _Flow(
    'changes location with OpenVPN',
    given: (app) {
      app.phone.keepAccount(profiles: {'openvpn'});
      app.phone
        ..choices['Protocol'] = 'openvpn'
        ..tunnel = app.phone.connectedAt('frankfurt-01', 'openvpn');
    },
    act: (app) =>
        app.controller.changeLocationAndConnect(_place(app, 'paris-01')),
    reaches: _reachedParis,
  ),
  _Flow(
    'changes location with OpenVPN, without a move',
    given: (app) {
      app.phone.keepAccount(profiles: {'wireguard', 'openvpn'});
      app.phone
        ..choices['Protocol'] = 'openvpn'
        ..tunnel = app.phone.connectedAt('frankfurt-01', 'openvpn');
      app.server.refusing['POST v1/devices/:id/location-migrations'] =
          'target_ca_mismatch';
    },
    act: (app) =>
        app.controller.changeLocationAndConnect(_place(app, 'paris-01')),
    reaches: _reachedParis,
  ),
  _Flow(
    'changes location with OpenVPN, whose move the server blocks',
    given: (app) {
      app.phone.keepAccount(profiles: {'wireguard', 'openvpn'});
      app.phone
        ..choices['Protocol'] = 'openvpn'
        ..tunnel = app.phone.connectedAt('frankfurt-01', 'openvpn');
      app.server.refusing['POST v1/devices/:id/location-migrations'] =
          'location_migration_blocked';
    },
    act: (app) =>
        app.controller.changeLocationAndConnect(_place(app, 'paris-01')),
    reaches: _reachedParis,
  ),
  _Flow(
    'changes location with AmneziaWG',
    given: (app) {
      app.phone.keepAccount(profiles: {'wireguard', 'amneziawg'});
      app.phone
        ..amneziaEngine = true
        ..identities.add('$account/awg')
        ..choices['Protocol'] = 'amneziawg'
        ..tunnel = app.phone.connectedAt('frankfurt-01', 'amneziawg');
    },
    act: (app) =>
        app.controller.changeLocationAndConnect(_place(app, 'paris-01')),
    reaches: _reachedParis,
  ),
  _Flow(
    'changes the location of a guest who only has AmneziaWG',
    given: (app) {
      _guest(app);
      app.server.enroll(guest, profiles: {'amneziawg'});
      app.phone
        ..amneziaEngine = true
        ..identities.add('$guest/awg')
        ..choices['Protocol'] = 'amneziawg'
        ..tunnel = app.phone.connectedAt('frankfurt-01', 'amneziawg');
      app.server.refusing['POST v1/devices/:id/profiles/wireguard'] =
          'capacity_unavailable';
    },
    before: (app) => app.server.refusing.clear(),
    act: (app) =>
        app.controller.changeLocationAndConnect(_place(app, 'paris-01')),
    reaches: _reachedParis,
  ),
  _Flow(
    'is refused a location without room',
    given: (app) {
      _account(app);
      app.phone.tunnel = app.phone.connectedAt('frankfurt-01', 'wireguard');
      app.server.refusing['POST v1/devices'] = 'server_full';
    },
    act: (app) =>
        app.controller.changeLocationAndConnect(_place(app, 'paris-01')),
    retry: (app) async {
      if (app.controller.locations.length == 1) return;
      await app.controller.changeLocationAndConnect(_place(app, 'paris-01'));
    },
    reaches: (app) => app.controller.locations.length == 1,
  ),
  _Flow(
    'refreshes the locations',
    given: _account,
    act: (app) => app.controller.refreshLocations(),
    reaches: (app) => app.controller.locations.length == 2,
  ),
  _Flow(
    'chooses',
    given: _account,
    act: (app) async {
      final controller = app.controller;
      await controller.setThemeMode(ThemeMode.dark);
      await controller.setLocale(const Locale('fr'));
      await controller.selectProtocolPreference(ProtocolPreference.openVpn);
      await controller.selectLocation(_place(app, 'paris-01'));
      if (!controller.isFavoriteLocation('paris-01')) {
        await controller.toggleFavoriteLocation(_place(app, 'paris-01'));
      }
      await controller.setAppExcluded('org.example.bank', true);
      await controller.setAutomaticDiagnostics(true);
    },
    reaches: (app) => app.phone.choices.length == 7,
  ),
  _Flow(
    'buys without an account',
    given: (app) => app.server.subscribed.clear(),
    act: (app) async {
      await app.controller.billing.loadPlans();
      final plan = app.controller.billing.plans.firstOrNull;
      if (plan != null) await app.controller.beginGuestPurchase(plan);
    },
    reaches: (app) => _signedIn(app) && app.controller.profile!.canUseVpn,
  ),
  _Flow(
    'finds a purchase again without an account',
    given: (app) => app.phone.ownPurchase(guest),
    act: (app) => app.controller.restoreGuestPurchases(),
    reaches: _signedIn,
  ),
  _Flow(
    'finds a purchase again behind the credential of another guest',
    given: (app) {
      app.phone
        ..guestCredential = guestSecret
        ..ownPurchase('guest-b');
    },
    act: (app) => app.controller.restoreGuestPurchases(),
    reaches: (app) => app.controller.profile?.userId == 'guest-b',
  ),
  _Flow(
    'creates the account of a guest',
    given: _guest,
    act: (app) => app.controller.claimGuestAccount(
      email: 'a@example.test',
      password: 'a long password',
    ),
    reaches: (app) => app.server.registered.contains(guest),
  ),
  _Flow(
    'reads the subscription',
    given: _account,
    act: (app) => app.controller.billing.refreshSubscription(),
    reaches: (app) => app.controller.billing.subscription!.hasAccess,
  ),
  _Flow(
    'subscribes with an account',
    given: (app) {
      _account(app);
      app.server.subscribed.clear();
    },
    act: (app) async {
      await app.controller.billing.loadPlans();
      final plan = app.controller.billing.plans.firstOrNull;
      if (plan != null) await app.controller.billing.purchase(plan);
    },
    reaches: (app) => app.controller.billing.subscription!.hasAccess,
  ),
  _Flow(
    'restores the purchase of an account',
    given: (app) {
      _account(app);
      app.server.subscribed.clear();
      app.phone.ownPurchase(account);
    },
    act: (app) => app.controller.billing.restorePurchases(),
    reaches: (app) => app.controller.billing.subscription!.hasAccess,
  ),
  _Flow(
    'blocks ads',
    given: _account,
    act: (app) async {
      await app.controller.loadAdBlocker();
      await app.controller.setAdBlocking(true);
    },
    reaches: (app) => app.server.adBlocking[account]!,
  ),
  _Flow(
    'blocks ads as a guest whose session the server ended',
    given: _guest,
    before: (app) => app.server.live.clear(),
    act: (app) async {
      await Future.wait([
        app.controller.loadAdBlocker(),
        app.controller.loadSmartDns(),
      ]);
      await app.controller.setAdBlocking(true);
    },
    reaches: (app) => app.server.adBlocking[guest] ?? false,
  ),
  _Flow(
    'blocks ads, and gets no answer',
    given: _account,
    before: (app) => app.server.losing.add('PUT v1/me/dns-filter'),
    act: (app) async {
      await app.controller.loadAdBlocker();
      await app.controller.setAdBlocking(true);
    },
    reaches: (app) => app.controller.adBlocking ?? false,
  ),
  _Flow(
    'looks for SmartDNS on a network without IPv4',
    given: _account,
    before: (app) => app.server.withoutIpv4.add('GET v1/me/smartdns'),
    act: (app) => app.controller.loadSmartDns(),
    reaches: (app) => app.controller.smartDnsWithoutIpv4,
  ),
  _Flow(
    'chooses a SmartDNS server',
    given: _account,
    act: (app) async {
      await app.controller.loadSmartDns();
      await app.controller.chooseSmartDnsNode('london-01');
    },
    reaches: (app) => app.controller.smartDnsChoice == 'london-01',
  ),
  _Flow(
    'authorizes an address of SmartDNS',
    given: _account,
    act: (app) async {
      await app.controller.loadSmartDns();
      await app.controller.authorizeSmartDnsIp();
    },
    reaches: (app) => app.controller.smartDns?.ip != null,
  ),
  _Flow(
    'removes the address of SmartDNS',
    given: (app) {
      _account(app);
      app.server.smartDns[account] = {
        'choice': 'default',
        'ip': '81.2.69.160',
        'changes': 0,
      };
    },
    act: (app) async {
      await app.controller.loadSmartDns();
      await app.controller.removeSmartDnsIp();
    },
    reaches: (app) => app.controller.smartDns?.ip == null,
  ),
  _Flow(
    'reads the devices',
    given: _account,
    act: (app) => app.controller.refreshDevices(),
    reaches: (app) => app.controller.currentDevice != null,
  ),
  _Flow(
    'removes another device',
    given: (app) {
      _account(app);
      app.server.enroll(account, id: 'device-b');
    },
    act: (app) async {
      final other = app.controller.deviceList.devices
          .where((device) => device.deviceId == 'device-b')
          .firstOrNull;
      if (other != null) await app.controller.revokeDevice(other);
    },
    reaches: (app) => app.controller.deviceList.devices.length == 1,
  ),
  _Flow(
    'removes this device',
    given: _account,
    act: (app) async {
      final own = app.controller.currentDevice;
      if (own != null) await app.controller.revokeDevice(own);
    },
    reaches: (app) => app.controller.deviceList.devices.isEmpty,
  ),
  _Flow(
    'renews the OpenVPN certificate',
    given: (app) {
      app.phone.keepAccount(profiles: {'openvpn'});
      app.phone
        ..choices['Protocol'] = 'openvpn'
        ..identities.add('$account/ovpn')
        ..certificate = true;
    },
    act: (app) => app.controller.renewOpenVpnProfile(),
    reaches: (app) =>
        app.asked.any((name) => name.endsWith('/profiles/openvpn/renew')),
  ),
  _Flow(
    'renews the OpenVPN certificate out of reach of the server',
    given: (app) {
      app.phone.keepAccount(profiles: {'openvpn'});
      app.phone
        ..choices['Protocol'] = 'openvpn'
        ..identities.add('$account/ovpn')
        ..certificate = true;
    },
    before: (app) => app.server.unreachable = true,
    act: (app) => app.controller.renewOpenVpnProfile(),
    reaches: (app) => app.phone.csrGiven.isNotEmpty,
  ),
  _Flow(
    'removes the AmneziaWG profile',
    given: (app) {
      app.phone.keepAccount(profiles: {'wireguard', 'amneziawg'});
      app.phone
        ..amneziaEngine = true
        ..identities.add('$account/awg');
    },
    act: (app) => app.controller.revokeAmneziaProfile(),
    reaches: (app) =>
        app.asked.contains('api:DELETE v1/devices/:id/profiles/amneziawg'),
    holds: (app) =>
        !'${app.server.records['devices']}'.contains('amneziawg') &&
        !app.phone.profiles.any((name) => name.endsWith('/awg')),
  ),
  _Flow(
    'prepares a diagnostic report',
    given: (app) {
      _account(app);
      app.phone.appVersion = '1.0.0';
    },
    act: (app) => app.controller.runDiagnostics(sendReport: false),
    reaches: (app) =>
        app.controller.diagnosticReport?.json.contains('always_on') ?? false,
  ),
  _Flow('signs in with Google', act: _google, reaches: _signedIn),
  _Flow(
    'registers with Google',
    given: (app) => app.server.googleOutcome = 'registration_required',
    act: (app) async {
      final google = await _google(app, GoogleAuthStep.registrationRequired);
      await google.completeProfile(
        countryCode: 'FR',
        termsAccepted: true,
        privacyAccepted: true,
      );
    },
    reaches: _signedIn,
  ),
  _Flow(
    'links Google by e-mail',
    given: (app) => app.server.googleOutcome = 'link_required',
    act: (app) async {
      final google = await _google(app, GoogleAuthStep.linkRequired);
      await google.requestEmailLink();
      await google.confirmEmailLink('123456');
    },
    reaches: _signedIn,
  ),
  _Flow(
    'links Google by password',
    given: (app) => app.server.googleOutcome = 'link_required',
    act: (app) async {
      final google = await _google(app, GoogleAuthStep.linkRequired);
      await google.linkWithPassword('a long password');
    },
    reaches: _signedIn,
  ),
  _Flow(
    'gives up Google',
    given: (app) => app.server.googleOutcome = 'registration_required',
    act: (app) async {
      await _google(app);
      await app.controller.googleAuth.cancel();
    },
    retry: (app) => app.controller.googleAuth.cancel(),
    reaches: (app) => app.phone.googleTicket == null,
  ),
  _Flow(
    'creates the account of a guest with Google',
    given: (app) {
      _guest(app);
      app.server.googleOutcome = 'guest_claim_required';
    },
    act: (app) async {
      final google = await _google(
        app,
        GoogleAuthStep.guestClaimRequired,
        GoogleAuthPurpose.claim,
      );
      await google.completeProfile(
        countryCode: 'FR',
        termsAccepted: true,
        privacyAccepted: true,
      );
    },
    reaches: (app) => app.server.registered.contains(guest),
  ),
];

const _opensGuest = 'POST v1/auth/guest';

/// Each opens a session: when the answer is lost, nobody knows its token, and
/// the server keeps it until its own end.
const _openingSessions = {
  _opensGuest,
  'POST v1/auth/guest/google-play/restore',
  'POST v1/auth/login',
  'POST v1/auth/register',
  'POST v1/auth/google/verify',
  'POST v1/auth/google/register',
  'POST v1/auth/google/link',
  'POST v1/auth/google/link/email/confirm',
};

/// Sent once: the server counts it in an hourly limit, or cannot tell that it
/// has already been done.
const _sentOnce = {
  ..._openingSessions,
  'POST v1/auth/guest/claim',
  'POST v1/auth/email/resend',
  'POST v1/auth/password/reset/request',
  'POST v1/auth/browser/context',
  'POST v1/auth/google/challenge',
  'POST v1/auth/google/claim',
  'POST v1/auth/google/link/email/request',
};

/// A change of the devices sent once as well: the server names there what it
/// decided (a node, IPv6 or the signer unavailable), and counts over a minute
/// at least.
bool _isDeviceChange(String route) =>
    route.contains('v1/devices') && !route.startsWith('GET');

/// What the page shows and what a restart would find.
Map<String, Object?> _end(WholeApp app) {
  final c = app.controller;
  return {
    'signed in': c.isSignedIn,
    'user': c.profile?.userId,
    'kind': c.profile?.identityKind,
    'vpn': c.profile?.canUseVpn,
    'home': c.canShowHome,
    'restoration': c.hasPendingAccountRestoration,
    'tunnel':
        '${c.tunnelState.phase.name} ${c.tunnelState.protocol?.name} '
        '${c.tunnelState.locationId}',
    'phone tunnel': app.phone.tunnel['status'],
    'theme': c.themeMode.name,
    'locale': c.locale?.languageCode,
    'protocol': c.protocolPreference.name,
    'location': c.selectedLocation?.id,
    'locations': [for (final place in c.locations) place.id],
    'favorites': c.favoriteLocationIds,
    'excluded': c.excludedApps,
    'diagnostics': c.automaticDiagnostics,
    'subscription': c.billing.subscription?.hasAccess,
    'smart dns': c.smartDnsChoice,
    'smart dns ip': c.smartDns?.ip,
    'report':
        '${c.diagnosticReport?.json.contains('always_on')} '
        '${c.diagnosticsPreparationFailed}',
    'devices': [for (final d in c.deviceList.devices) d.deviceId],
    'ends': app.phone.ends,
    for (final e in app.phone.records.entries) 'phone ${e.key}': e.value,
    for (final e in app.server.records.entries) 'server ${e.key}': e.value,
  }.map((key, value) => MapEntry(key, '$value'));
}

/// What the app says of a failure.
Set<String> _said(WholeApp app) {
  final c = app.controller;
  return {
    if (c.notice case final notice?)
      '${notice.messageKey} ${notice.arguments['code'] ?? ''}',
    c.guestMessageKey,
    c.billing.messageKey,
    c.googleAuth.state.messageKey,
    if (c.adBlockerLoadFailed) 'ad blocker unread',
    if (c.adBlockerSaveFailed) 'ad blocker unsaved',
    if (c.smartDnsLoadFailed)
      'SmartDNS unread${c.smartDnsWithoutIpv4 ? ' without IPv4' : ''}',
    if (c.smartDnsFailure != null) 'SmartDNS unsaved',
    if (c.favoritesSaveFailed) 'favorites unsaved',
    if (c.favoritesLoadFailed) 'favorites unread',
    if (c.excludedAppsSaveFailed) 'excluded apps unsaved',
    if (c.excludedAppsLoadFailed) 'excluded apps unread',
    if (c.diagnosticsPreferenceFailed) 'diagnostics unsaved',
  }.nonNulls.toSet();
}

Map<String, String> _gap(
  Map<String, Object?> right,
  Map<String, Object?> now,
) => {
  for (final key in right.keys)
    if (right[key] != now[key]) key: '${right[key]} -> ${now[key]}',
};

/// The changes the server accepted more often than in [right]. The end of a
/// session nobody uses is not one of them, and a device is registered or
/// completed by either of two requests.
Map<String, int> _extra(List<String> right, List<String> now) {
  Map<String, int> count(List<String> accepted) {
    final times = <String, int>{};
    for (final route in accepted) {
      if (route == 'POST v1/auth/logout') continue;
      final change = route.startsWith('POST v1/devices') ? _enrolment : route;
      times[change] = (times[change] ?? 0) + 1;
    }
    return times;
  }

  final before = count(right);
  return {
    for (final MapEntry(:key, :value) in count(now).entries)
      if (value > (before[key] ?? 0)) key: value - (before[key] ?? 0),
  };
}

const _enrolment = 'POST v1/devices';

/// Answered without the encrypted storage: it refuses none of them.
const _notStorage = {
  'getDiagnosticMetadata',
  'getDiagnosticSnapshot',
  'networkReachability',
  'amneziaEngine',
  'stealthEngine',
  'anotherVpnActive',
  'privateDnsProviderOnVpn',
  'requestInAppReview',
  'listLaunchableApps',
  'getAppIcon',
  'setNotificationLocale',
  'openVpnSettings',
  'exportDiagnosticReport',
  'getOpenVpnIdentityUse',
  'setAppRequest',
  'deferOpenVpnProfileRequests',
  'getCapabilities',
  'signIn',
  'cancelSignIn',
  'clearCredentialState',
  'queryPremiumPlans',
  'queryOwnedPurchases',
  'launchSubscription',
  'openSubscriptionManagement',
  'invalidateAccount',
};

/// The commands of the tunnel, never sent twice from here: only native code
/// asks the storage again for them, step by step.
const _repeatedByNative = {
  'connectWireGuard',
  'connectAmneziaWg',
  'connectOpenVpn',
  'connectPreparedProfile',
  'connectCachedWireGuard',
  'disconnect',
  'disconnectByUser',
};

/// What native code also answers when it cannot reach a key for a moment.
const _otherCodes = {
  'hasAmneziaIdentity': ['wireguard_identity_store_failed'],
  'renewRevokedWireGuardKey': ['wireguard_identity_store_failed'],
  'cacheWireGuardProfile': ['wireguard_identity_store_failed'],
  'cacheAmneziaProfile': ['wireguard_identity_store_failed'],
  'storageWriteCurrentDevice': ['wireguard_identity_store_failed'],
  'getOrCreateOpenVpnCsr': [
    'openvpn_key_generation_failed',
    'openvpn_csr_generation_failed',
  ],
};

/// Written in the client, and asked for by nothing in the app.
const _unplayed = {
  'api:POST v1/auth/email/verify',
  'api:POST v1/auth/password/reset/confirm',
  'api:PUT v1/me',
  'api:GET v1/devices/:id/profiles',
};

/// A refusal of the request [name], and whether the user sees nothing of it.
Iterable<(String, Object, bool)> _refusals(WholeApp app, String name) sync* {
  if (name.startsWith('phone:')) {
    final method = name.substring(6);
    if (_notStorage.contains(method) || _repeatedByNative.contains(method)) {
      return;
    }
    yield (
      'the storage',
      method.endsWith('PendingAuthentication')
          ? 'secure_storage_failed'
          : method.contains(RegExp(r'Read|Status$|^has|^get|^read'))
          ? 'secure_storage_read_failed'
          : 'secure_storage_write_failed',
      true,
    );
    for (final code in _otherCodes[method] ?? const <String>[]) {
      yield (code, code, true);
    }
    return;
  }
  final route = name.substring(4);
  final repeated =
      !_sentOnce.contains(route) &&
      (!_isDeviceChange(route) || route.endsWith('/stealth'));
  final server = app.server;
  if (server.unreachable || server.withoutIpv4.contains(route)) return;
  yield ('429 for 2 s', server.refusal(429, 'rate_limited', after: 2), true);
  // Google has its own refusals: no change of the account holds it back.
  if (!route.contains('google') && !route.endsWith('browser/context')) {
    const code = 'account_changed_concurrently';
    yield ('409 in progress', server.refusal(409, code), true);
  }
  yield ('429', server.refusal(429, 'rate_limited'), repeated);
  yield ('503', server.refusal(503, 'service_unavailable'), repeated);
  yield ('no network', const ApiNetworkException(stage: 'connect'), false);
  yield ('a lost answer', const LostAnswer(), false);
}

/// What only gets ready for the next connection, which does it otherwise. The
/// tile offers no place while the server has not told where the device is.
const _prepared = {
  'phone tile',
  'devices',
  'phone devices',
  'phone profiles',
  'phone identities',
  'server devices',
};

const _openSessions = 'server open sessions';
const _timesConnected = 'phone review';

Future<WholeApp> _begin(WidgetTester tester, _Flow flow) async {
  final app = WholeApp(tester);
  flow.given?.call(app);
  flow.opened ? await app.start() : app.open();
  flow.before?.call(app);
  return app;
}

/// Drops the timing lines of every request: nothing here reads them, and they
/// were nine tenths of the log of the whole suite.
void _sweep(String name, WidgetTesterCallback body) => testWidgets(
  name,
  (tester) => runZoned(
    () => body(tester),
    zoneSpecification: ZoneSpecification(
      print: (_, parent, zone, line) {
        if (!line.startsWith('FuzeVpnTiming ')) parent.print(zone, line);
      },
    ),
  ),
);

void main() {
  for (final flow in _flows) {
    _sweep('${flow.name}, whatever is refused for a moment', (tester) async {
      final whole = await _begin(tester, flow);
      whole.refuse(null);
      await whole.play(() => flow.act(whole));
      expect(flow.reaches(whole), isTrue, reason: 'nothing refused');
      final asked = whole.asked.toList();
      final accepted = whole.server.accepted.toList();
      final right = _end(whole);
      final message = _said(whole);
      final open = whole.server.live.length;
      await whole.close();

      final wrong = <String>[];
      final seen = <String, int>{};
      for (final name in asked) {
        final joined = name == 'api:${flow.joins}';
        final occurrence = seen[name] = (seen[name] ?? 0) + 1;
        for (final (kind, failure, unseen, times) in [
          for (final (kind, failure, unseen) in _refusals(whole, name)) ...[
            (kind, failure, unseen || joined && failure is! LostAnswer, 1),
            if (unseen) ('$kind, twice', failure, unseen, 2),
          ],
        ]) {
          final app = await _begin(tester, flow);
          app.refuse(Refusal(name, occurrence, failure, times: times));
          await app.play(() => flow.act(app));
          // Android answers for the end of a session, and the app then sends it.
          bool repeated() =>
              name == 'phone:sessionLogout' ||
              app.asked.where((other) => other == name).length >=
                  occurrence + times;
          // Refused as the app was settling, it is asked again a moment later.
          if (unseen && !repeated()) await app.settle();
          // Others may ask the same at the same time, refused or not, as the
          // tap that takes over from the preparation the refusal delayed, and
          // the preparation after the connection, which reads both profiles.
          final delay = switch (kind) {
            _ when kind.contains('for 2 s') => const Duration(seconds: 2),
            _ when failure is String => StorageRetry.pauses.first,
            _ => const Duration(milliseconds: 400),
          };
          final early =
              app.askedAgainWithin(delay, name, occurrence) -
                  whole.askedAgainWithin(delay, name, occurrence) >
              switch (name) {
                _ when !flow.takesOver => 0,
                'phone:hasCachedProfile' => 1 + 2,
                _ => 1,
              };
          final extra = _extra(accepted, app.server.accepted);
          final said = _said(app).difference(message);
          final once = _gap(right, _end(app));
          // The control read rotated access and then succeeded. With two
          // extra refusals, success would now require a fourth automatic GET.
          // Require the three exact replies, a visible stop and recovery by
          // a new action. Other reads still have to complete transparently.
          final exhausted =
              name == 'api:GET v1/devices' &&
              times == 2 &&
              flow.act == _connect &&
              occurrence <= 2 &&
              whole.deviceReadStatuses.length >= 2 &&
              whole.deviceReadStatuses.first == 401 &&
              whole.deviceReadStatuses[1] == 200;
          if (exhausted) {
            final status = (failure as ApiHttpResponse).statusCode;
            final expected = <int>[401]..insertAll(occurrence - 1, [
              status,
              status,
            ]);
            expect(app.deviceReadStatuses, expected, reason: flow.name);
            expect(app.asked.where((other) => other == name), hasLength(3));
            expect(said, isNotEmpty);
            expect(_connected(app), isFalse);
            expect(early, isFalse);
          }
          // The same key gives back the same device: a tap that takes over from
          // the preparation the refusal delayed, or a change whose answer was
          // lost, asks for it once more.
          if (flow.takesOver ||
              (failure is LostAnswer && _isDeviceChange(name))) {
            extra.removeWhere(
              (route, more) => _isDeviceChange(route) && more == 1,
            );
          }
          // The storage may delay it too much to join: it then makes its own,
          // and the other session is ended ([_openSessions] would tell).
          if (extra[flow.joins] == 1) extra.remove(flow.joins);
          var gap = once;
          for (var more = 0; more < 2 && gap.isNotEmpty; more++) {
            await app.play(() => app.controller.onAppResumed());
            await app.play(() => flow.again(app));
            gap = _gap(right, _end(app))..remove(_timesConnected);
          }
          final onlyPrepared = gap.keys.every(_prepared.contains);
          if (gap.isNotEmpty && onlyPrepared) {
            app.server.refusing.clear();
            await app.play(() => _connect(app));
            final own = app.controller.deviceList.devices;
            if (_connected(app) && own.length == 1) gap = const {};
          }
          if (gap.keys.join() == _openSessions) {
            // A guest session renewed ahead waits for a later return, and one
            // whose token never arrived stays open.
            final more = app.server.live.length - open;
            final lost =
                failure is LostAnswer &&
                _openingSessions.contains(name.substring(4));
            if (more == (lost ? 1 : -1)) gap = const {};
          }
          void tell(String what) =>
              wrong.add('$kind, $name #$occurrence: $what');
          if (extra.isNotEmpty) tell('asked too often $extra');
          if (exhausted) {
            if (!flow.reaches(app)) tell('manual retry failed');
          } else if (unseen && !flow.without.contains(name)) {
            if (!repeated()) tell('not asked again');
            if (early) tell('asked again too early');
          }
          if (unseen && !exhausted && (once.isNotEmpty || said.isNotEmpty)) {
            tell('seen: $said $once');
          } else if (said.isEmpty &&
              !flow.quiet &&
              once.keys.any(
                (key) => key != _openSessions && !_prepared.contains(key),
              )) {
            tell('not told: $once');
          }
          if (gap.isNotEmpty) tell('does not recover: $gap');
          if (flow.holds?.call(app) == false) tell('undone since');
          await app.close();
        }
      }
      expect(wrong, isEmpty, reason: wrong.join('\n'));
    });
  }

  _sweep('every request of the app belongs to a flow', (tester) async {
    final asked = <String>{};
    for (final flow in _flows) {
      final app = await _begin(tester, flow);
      await app.play(() => flow.act(app));
      asked.addAll(app.asked);
      await app.close();
    }
    String read(String path) => File(path).readAsStringSync();
    final written = {
      for (final path in [
        'lib/native_vpn_bridge.dart',
        'lib/core/google_credentials.dart',
      ])
        for (final match in RegExp(
          r"_(?:invoke|read|stored)\w*(?:<[^(]*>)?\(\s*'(\w+)'",
        ).allMatches(read(path)))
          'phone:${match[1]}',
      for (final match in RegExp(
        r"'(GET|POST|PUT|PATCH|DELETE)',\s*'(v1/[^']+)'",
      ).allMatches(read('lib/core/api_client.dart')))
        'api:${match[1]} '
            '${match[2]!.replaceAll(RegExp(r'\$\{[^}]*\}|\$\w+'), ':id')}',
    };
    expect(written.length, greaterThan(100));
    expect(
      written
          .difference(asked)
          .difference(_unplayed)
          .where((name) => !_notStorage.contains(name.split(':').last))
          .where((name) => !_repeatedByNative.contains(name.split(':').last)),
      isEmpty,
    );
  });
}
