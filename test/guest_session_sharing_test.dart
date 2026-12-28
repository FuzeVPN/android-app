// The server opens a session for every request: two works that need one at the
// same moment share it, and one that nobody adopts is ended at the server.
import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/core/api_client.dart';

import 'support/whole_app_rig.dart';

const _opens = 'POST v1/auth/guest';
const _reads = 'GET v1/me';
const _ends = 'POST v1/auth/logout';

void main() {
  late WholeApp app;

  int asked(String route) =>
      app.asked.where((name) => name == 'api:$route').length;
  void hold(String route) => app.server.held[route] = Completer<void>();
  Completer<void> release(String route) => app.server.held.remove(route)!;

  /// [step] goes as far as the server lets it.
  Future<void> begin(Future<void> Function() step) {
    unawaited(step());
    return app.tester.pump(const Duration(seconds: 1));
  }

  /// The app is open on a guest whose session has a minute left. It asks for
  /// another one ahead, and a connection needs one too.
  Future<void> openRenewingAhead(WidgetTester tester) async {
    app = WholeApp(tester);
    app.phone.keepGuest(
      expiresAt: DateTime.now()
          .toUtc()
          .add(const Duration(minutes: 1))
          .toIso8601String(),
    );
    hold(_opens);
    app.open();
    await begin(app.controller.initialize);
    expect(app.controller.isSignedIn, isTrue);
    expect(asked(_opens), 1);
  }

  testWidgets('a connection joins the session requested ahead', (tester) async {
    await openRenewingAhead(tester);
    await begin(app.controller.connect);
    release(_opens).complete();
    await app.settle();

    expect(app.controller.isConnected, isTrue);
    expect(asked(_opens), 1);
    expect(asked(_ends), 0);
    expect(app.phone.records['session'], guest);
    await app.close();
  });

  testWidgets('a connection joins the session being read', (tester) async {
    await openRenewingAhead(tester);
    hold(_reads);
    release(_opens).complete();
    await tester.pump(const Duration(seconds: 1));
    await begin(app.controller.connect);
    release(_reads).complete();
    await app.settle();

    expect(app.controller.isConnected, isTrue);
    expect(asked(_opens), 1);
    expect(asked(_ends), 0);
    expect(app.phone.records['session'], guest);
    await app.close();
  });

  testWidgets('a connection asks again for a joined request that is lost', (
    tester,
  ) async {
    await openRenewingAhead(tester);
    await begin(app.controller.connect);
    release(_opens).completeError(const ApiNetworkException(stage: 'http'));
    await app.settle();

    expect(app.controller.isConnected, isTrue);
    expect(asked(_opens), 2);
    await app.close();
  });

  for (final (what, refusal) in const [
    ('500', ApiException(statusCode: 500, errorCode: 'server_error')),
    ('502', ApiException(statusCode: 502, errorCode: 'api_error')),
    ('503', ApiException(statusCode: 503, errorCode: 'service_unavailable')),
    ('429', ApiException(statusCode: 429, errorCode: 'rate_limited')),
    ('a portal', ApiProtocolException(statusCode: 302)),
  ]) {
    testWidgets('a connection asks for itself once the request it joined is '
        'refused for a moment: $what', (tester) async {
      await openRenewingAhead(tester);
      await begin(app.controller.connect);
      release(_opens).completeError(refusal);
      // Not before that moment has passed.
      await tester.pump(const Duration(milliseconds: 300));
      expect(asked(_opens), 1);
      expect(app.controller.isConnecting, isTrue);
      await app.settle();

      expect(app.controller.isConnected, isTrue);
      expect(app.controller.notice, isNull);
      expect(app.controller.guestMessageKey, isNull);
      expect(asked(_opens), 2);
      expect(app.server.records['open sessions'], hasLength(2));
      expect(app.phone.records['session'], guest);
      await app.close();
    });
  }

  for (final (what, refusal, signedIn) in const [
    (
      'for a delay',
      ApiException(
        statusCode: 429,
        errorCode: 'rate_limited',
        retryAfterSeconds: 60,
      ),
      true,
    ),
    (
      'for good',
      ApiException(statusCode: 409, errorCode: 'account_login_required'),
      false,
    ),
  ]) {
    testWidgets('a refusal of the joined request $what holds the connection '
        'too', (tester) async {
      await openRenewingAhead(tester);
      await begin(app.controller.connect);
      release(_opens).completeError(refusal);
      await app.settle();

      expect(app.controller.isConnected, isFalse);
      expect(app.controller.notice, isNotNull);
      expect(app.controller.isSignedIn, signedIn);
      expect(asked(_opens), 1);
      await app.close();
    });
  }

  testWidgets('a connection given up after the refusal it joined says and '
      'starts nothing', (tester) async {
    await openRenewingAhead(tester);
    await begin(app.controller.connect);
    release(_opens).completeError(
      const ApiException(statusCode: 503, errorCode: 'service_unavailable'),
    );
    await tester.pump(const Duration(milliseconds: 100));
    await begin(app.controller.cancelConnectionAttempt);
    await app.settle();

    expect(app.controller.isConnected, isFalse);
    expect(app.controller.isSignedIn, isTrue);
    expect(app.controller.guestMessageKey, isNull);
    expect(app.controller.notice, isNull);
    await app.close();
  });

  testWidgets('signing out after the refusal a connection joined opens no '
      'session', (tester) async {
    await openRenewingAhead(tester);
    await begin(app.controller.connect);
    release(_opens).completeError(
      const ApiException(statusCode: 503, errorCode: 'service_unavailable'),
    );
    await tester.pump(const Duration(milliseconds: 100));
    await begin(app.controller.signOut);
    await app.settle();

    expect(asked(_opens), 1);
    expect(app.phone.records['session'], isNull);
    expect(app.server.records['open sessions'], isEmpty);
    await app.close();
  });

  testWidgets('leaving a connection leaves the session it shares in use', (
    tester,
  ) async {
    await openRenewingAhead(tester);
    await begin(app.controller.connect);
    await begin(app.controller.disconnect);
    release(_opens).complete();
    await app.settle();

    expect(app.controller.isConnected, isFalse);
    expect(app.controller.isSignedIn, isTrue);
    expect(asked(_opens), 1);
    expect(app.phone.records['session'], guest);
    await app.close();
  });

  testWidgets('a session received after signing out is ended', (tester) async {
    await openRenewingAhead(tester);
    await begin(app.controller.signOut);
    release(_opens).complete();
    await app.settle();

    expect(app.phone.records['session'], isNull);
    expect(app.server.records['open sessions'], isEmpty);
    await app.close();
  });

  testWidgets(
    'a purchase told while the next session is stored opens the VPN',
    (tester) async {
      app = WholeApp(tester);
      app.phone.keepGuest(expiresAt: dateIn(const Duration(days: 5)));
      app.server.subscribed.clear();
      app.refuse(
        Refusal(
          'phone:storageReplaceGuestSession',
          1,
          'secure_storage_write_failed',
          // Told during the pause before that write is asked again.
          onMet: () => app.phone.buy('owner-$guest'),
        ),
      );
      await app.start();
      expect(asked(_opens), 1);
      expect(app.controller.billing.subscription?.hasAccess, isTrue);
      expect(app.controller.profile?.canUseVpn, isTrue);
      await app.play(app.controller.connect);
      expect(app.controller.isConnected, isTrue);
      expect(app.controller.notice, isNull);
      await app.close();
    },
  );

  testWidgets('a purchase told while the session asked for is stored opens the '
      'VPN', (tester) async {
    app = WholeApp(tester);
    app.phone.keepGuest();
    app.server.subscribed.clear();
    await app.start();
    expect(app.controller.profile?.canUseVpn, isFalse);
    app.refuse(
      Refusal('api:GET v1/devices', 1, app.server.refusal(401, 'unauthorized')),
      Refusal(
        'phone:storageReplaceGuestSession',
        1,
        'secure_storage_write_failed',
        onMet: () => app.phone.buy('owner-$guest'),
      ),
    );
    await app.play(app.controller.refreshDevices);
    expect(asked(_opens), 1);
    expect(app.controller.billing.subscription?.hasAccess, isTrue);
    expect(app.controller.profile?.canUseVpn, isTrue);
    await app.close();
  });

  testWidgets('a move goes on though the connection that renewed the session '
      'is given up', (tester) async {
    app = WholeApp(tester);
    app.phone
      ..keepGuest()
      ..choices['Protocol'] = 'openvpn';
    app.server.enroll(guest, profiles: {'wireguard', 'openvpn'});
    await app.start();
    late final Future<void> left;
    app.refuse(
      Refusal(
        'api:GET v1/devices/:id/location-migrations/:id',
        1,
        app.server.refusal(401, 'unauthorized'),
      ),
      Refusal(
        'phone:storageReplaceGuestSession',
        1,
        'secure_storage_write_failed',
        onMet: () => left = app.controller.cancelConnectionAttempt(),
      ),
    );
    await app.play(
      () => app.controller.changeLocationAndConnect(
        app.controller.locations.firstWhere((place) => place.id == 'paris-01'),
      ),
    );
    await app.play(() => left);
    expect(asked(_opens), 1);
    expect(app.controller.isConnected, isFalse);
    expect(app.server.records['moves under way'], isEmpty);
    expect(app.controller.isLocationMigrationLocked, isFalse);
    await app.close();
  });

  for (final connected in [false, true]) {
    testWidgets('a session over while the device moves still ends at the '
        'destination, ${connected ? 'connected' : 'idle'} before', (
      tester,
    ) async {
      app = WholeApp(tester);
      app.phone
        ..keepGuest()
        ..choices['Protocol'] = 'openvpn';
      app.server.enroll(guest, profiles: {'wireguard', 'openvpn'});
      if (connected) {
        app.phone.tunnel = app.phone.connectedAt('frankfurt-01', 'openvpn');
      }
      await app.start();
      app.refuse(
        Refusal(
          'api:GET v1/devices/:id/location-migrations/:id',
          1,
          app.server.refusal(401, 'unauthorized'),
        ),
      );
      await app.play(
        () => app.controller.changeLocationAndConnect(
          app.controller.locations.firstWhere(
            (place) => place.id == 'paris-01',
          ),
        ),
      );
      expect(asked(_opens), 1);
      expect(app.controller.isConnected, isTrue);
      expect(app.controller.tunnelState.locationId, 'paris-01');
      expect(app.controller.notice, isNull);
      await app.close();
    });
  }
}
