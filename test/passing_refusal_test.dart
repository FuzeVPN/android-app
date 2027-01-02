// What a refusal of a moment may cost, beside the sweep that refuses each
// request in turn (passing_refusal_sweep_test.dart): the state it leaves, the
// time it takes, and what the user does meanwhile.
import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/core/api_client.dart';

import 'support/whole_app_rig.dart';

void main() {
  int asked(WholeApp app, String name) =>
      app.asked.where((other) => other == name).length;

  /// Connects without letting time pass faster than the user sees it, and
  /// says how long it took.
  Future<Duration> timeToConnect(WholeApp app) async {
    const step = Duration(milliseconds: 100);
    var waited = Duration.zero;
    app.controller.connect().ignore();
    while (!app.controller.isConnected && waited < const Duration(minutes: 1)) {
      await app.tester.pump(step);
      waited += step;
    }
    return waited;
  }

  testWidgets('a storage out for a while costs no guest session later', (
    tester,
  ) async {
    final app = WholeApp(tester);
    app.phone.keepGuest();
    await app.start();
    app.refuse(
      Refusal.lasting(
        'phone:storageWriteThemeMode',
        'secure_storage_write_failed',
      ),
    );
    await app.play(() => app.controller.setThemeMode(ThemeMode.dark));
    app.refuse(null);
    await tester.pump(const Duration(hours: 1));
    app.server.live.clear();
    app.phone.profiles.clear();
    app.refuse(
      Refusal(
        'phone:storageReplaceGuestSession',
        1,
        'secure_storage_write_failed',
      ),
    );
    await app.play(app.controller.connect);
    expect(app.phone.ends, isEmpty);
    expect(app.controller.isConnected, isTrue);
    await app.close();
  });

  // A connection hears the storage answer before it writes the session, which
  // ends the outage. Nothing does before a choice.
  testWidgets('a storage out for a while loses no choice later', (
    tester,
  ) async {
    const write = 'phone:storageWriteLocale';
    final app = WholeApp(tester);
    app.phone.keepAccount();
    await app.start();
    app.refuse(
      Refusal.lasting(
        'phone:storageWriteThemeMode',
        'secure_storage_write_failed',
      ),
    );
    await app.play(() => app.controller.setThemeMode(ThemeMode.dark));
    expect(app.controller.notice, isNotNull);
    app.refuse(null);
    await tester.pump(const Duration(hours: 1));
    app.controller.clearNotice();
    app.refuse(Refusal(write, 1, 'secure_storage_write_failed'));
    await app.play(() => app.controller.setLocale(const Locale('fr')));
    expect(asked(app, write), 2);
    expect(app.phone.choices['Locale'], 'fr');
    expect(app.controller.notice, isNull);
    await app.close();
  });

  testWidgets('a permission asked for is not asked again once given up', (
    tester,
  ) async {
    const permission = 'phone:requestVpnPermission';
    final app = WholeApp(tester);
    app.phone.keepAccount();
    await app.start();
    late final Future<void> left;
    app.refuse(
      Refusal(
        permission,
        1,
        'secure_storage_read_failed',
        onMet: () => Timer(
          const Duration(milliseconds: 50),
          () => left = app.controller.cancelConnectionAttempt(),
        ),
      ),
    );
    await app.play(app.controller.connect);
    await app.play(() => left);
    expect(asked(app, permission), 1);
    expect(app.controller.isTunnelActive, isFalse);
    expect(app.controller.notice, isNull);
    await app.close();
  });

  group('an AmneziaWG profile whose removal', () {
    const removal = 'api:DELETE v1/devices/:id/profiles/amneziawg';

    Future<WholeApp> withProfile(WidgetTester tester) async {
      final app = WholeApp(tester);
      app.phone
        ..keepAccount(profiles: {'wireguard', 'amneziawg'})
        ..amneziaEngine = true
        ..identities.add('$account/awg');
      await app.start();
      return app;
    }

    testWidgets('got no answer stays removed', (tester) async {
      final app = await withProfile(tester);
      app.refuse(Refusal(removal, 1, const LostAnswer()));
      await app.play(app.controller.revokeAmneziaProfile);
      await app.play(app.controller.onAppResumed);
      expect('${app.server.records['devices']}', isNot(contains('amneziawg')));
      expect(app.phone.profiles, isNot(contains(endsWith('/awg'))));
      await app.close();
    });

    for (final twice in [false, true]) {
      testWidgets('was done ${twice ? 'in two places' : 'in one place'} stays '
          'removed there after a stay elsewhere', (tester) async {
        final app = await withProfile(tester);
        final c = app.controller;
        Future<void> goTo(String id) => app.play(
          () => c.changeLocationAndConnect(
            c.locations.firstWhere((place) => place.id == id),
          ),
        );
        await app.play(c.revokeAmneziaProfile);
        await goTo('paris-01');
        // Nobody removed it there: it is prepared as anywhere else.
        expect(c.hasAmneziaProfile, isTrue);
        if (twice) {
          await app.play(c.disconnect);
          await app.play(c.revokeAmneziaProfile);
        }
        await goTo('frankfurt-01');
        expect(c.isConnected, isTrue);
        expect(
          '${app.server.records['devices']}',
          isNot(contains('amneziawg')),
        );
        expect(app.phone.profiles, isNot(contains(endsWith('/awg'))));
        await app.close();
      });
    }

    testWidgets('never left is still prepared', (tester) async {
      final app = await withProfile(tester);
      final c = app.controller;
      app.server.unreachable = true;
      await app.play(c.revokeAmneziaProfile);
      expect(c.notice?.messageKey, 'notice.api.message');
      app.server.unreachable = false;
      await app.play(c.onAppResumed);
      for (final id in ['paris-01', 'frankfurt-01']) {
        await app.play(
          () => c.changeLocationAndConnect(
            c.locations.firstWhere((place) => place.id == id),
          ),
        );
        expect(c.isConnected, isTrue);
      }
      expect(
        app.phone.profiles,
        contains('$account/device-a/frankfurt-01/awg'),
      );
      await app.close();
    });

    testWidgets('got no answer and was not done is prepared again', (
      tester,
    ) async {
      final app = await withProfile(tester);
      final c = app.controller;
      // The server never got it, which only its next list tells.
      app.refuse(Refusal(removal, 1, const ApiNetworkException(stage: 'http')));
      await app.play(c.revokeAmneziaProfile);
      expect('${app.server.records['devices']}', contains('amneziawg'));
      app.phone.profiles.clear();
      await app.play(c.onAppResumed);
      expect(c.hasAmneziaProfile, isTrue);
      expect(
        app.phone.profiles,
        contains('$account/device-a/frankfurt-01/awg'),
      );
      await app.close();
    });

    testWidgets('waited is not sent once signed out', (tester) async {
      final app = await withProfile(tester);
      app.refuse(
        Refusal(removal, 1, app.server.refusal(429, 'rate_limited', after: 2)),
      );
      final removing = app.controller.revokeAmneziaProfile();
      await tester.pump(const Duration(milliseconds: 500));
      expect(asked(app, removal), 1);
      await app.play(app.controller.signOut);
      await app.play(() => removing);
      expect(asked(app, removal), 1);
      await app.close();
    });
  });

  testWidgets('an attempt given up replaces no OpenVPN key of the next one', (
    tester,
  ) async {
    const renewal = 'POST v1/devices/:id/profiles/openvpn/renew';
    final app = WholeApp(tester);
    app.phone
      ..keepAccount(profiles: {'wireguard', 'openvpn'})
      ..identities.add('$account/ovpn')
      ..choices['Protocol'] = 'openvpn'
      ..certificateExpired = true;
    // The certificate of the request that waits is over: the API wants
    // another key.
    app.server.expiredCsr.add('csr-1');
    app.server.latency[renewal] = const Duration(milliseconds: 40);
    await app.start();
    final c = app.controller;
    late final Future<void> second;
    app.refuse(
      Refusal(
        'phone:getOrCreateOpenVpnCsr',
        2,
        'openvpn_identity_store_failed',
        // Cancel, then Connect; that certificate takes a little longer.
        onMet: () => Timer(const Duration(milliseconds: 50), () {
          app.server.latency[renewal] = const Duration(milliseconds: 200);
          second = c.cancelConnectionAttempt().then((_) => c.connect());
        }),
      ),
    );
    await app.play(c.connect);
    await app.play(() => second);
    expect(app.phone.csrGiven, ['csr-1', 'csr-1', 'csr-2']);
    expect(c.isConnected, isTrue, reason: '${c.notice?.diagnosticCode}');
    await app.close();
  });

  group('Automatic does not wait for refused Stealth entries', () {
    const entries = 'api:POST v1/devices/:id/stealth';
    for (final (kind, status, after) in [
      ('a failure of the API', 500, null),
      ('a delay', 429, 5),
    ]) {
      Future<WholeApp> refused(WidgetTester tester) async {
        final app = WholeApp(tester);
        app.phone
          ..keepAccount()
          ..stealthEngine = true;
        app.server.stealthOffered = true;
        await app.start();
        app.phone.stealth.clear();
        app.refuse(
          Refusal.lasting(
            entries,
            app.server.refusal(status, 'unavailable', after: after),
          ),
        );
        return app;
      }

      testWidgets('for $kind', (tester) async {
        final app = await refused(tester);
        expect(
          await timeToConnect(app),
          lessThan(const Duration(milliseconds: 500)),
        );
        await app.close();
      });

      testWidgets('while the preparation already waits for $kind', (
        tester,
      ) async {
        final app = await refused(tester);
        // Back in the app, the entries are asked for in the background.
        app.controller.onAppPaused();
        unawaited(app.controller.onAppResumed());
        for (var i = 0; i < 20 && asked(app, entries) == 0; i++) {
          await tester.pump(const Duration(milliseconds: 20));
        }
        expect(asked(app, entries), 1);
        expect(
          await timeToConnect(app),
          lessThan(const Duration(milliseconds: 500)),
        );
        await app.close();
      });
    }
  });

  // The API answers it once it waited for the other change itself: it wrote
  // nothing, and takes the same request at once.
  group('Stealth entries that another change of the account holds', () {
    const entries = 'api:POST v1/devices/:id/stealth';

    Future<WholeApp> withoutEntries(WidgetTester tester) async {
      final app = WholeApp(tester);
      app.phone
        ..keepAccount()
        ..stealthEngine = true
        ..onlyStealthPasses = true;
      app.server.stealthOffered = true;
      await app.start();
      app.phone.stealth.clear();
      return app;
    }

    Object held(WholeApp app) =>
        app.server.refusal(409, 'account_changed_concurrently');

    testWidgets('still serve Automatic, which has no other way', (
      tester,
    ) async {
      final app = await withoutEntries(tester);
      app.refuse(Refusal(entries, 1, held(app)));
      expect(await timeToConnect(app), lessThan(const Duration(seconds: 1)));
      expect(asked(app, entries), 2);
      expect(app.controller.notice, isNull);
      await app.close();
    });

    testWidgets('still serve it once the preparation waits for them', (
      tester,
    ) async {
      final app = await withoutEntries(tester);
      app.refuse(Refusal(entries, 1, held(app)));
      app.controller.onAppPaused();
      unawaited(app.controller.onAppResumed());
      for (var i = 0; i < 20 && asked(app, entries) == 0; i++) {
        await tester.pump(const Duration(milliseconds: 20));
      }
      expect(asked(app, entries), 1);
      expect(
        await timeToConnect(app),
        lessThan(const Duration(milliseconds: 500)),
      );
      expect(asked(app, entries), 2);
      await app.close();
    });

    testWidgets('hold Automatic for one more request at most', (tester) async {
      final app = await withoutEntries(tester);
      app.phone.onlyStealthPasses = false;
      app.refuse(Refusal.lasting(entries, held(app)));
      expect(await timeToConnect(app), lessThan(const Duration(seconds: 1)));
      final before = app.asked.takeWhile(
        (name) => name != 'phone:connectPreparedProfile',
      );
      expect(before.where((name) => name == entries).length, 2);
      await app.close();
    });
  });

  // The relay takes fifteen seconds to say that the server behind it is off.
  for (final prepared in [false, true]) {
    testWidgets('a launch waits only once for a refusal long to come '
        '(prepared tunnel: $prepared)', (tester) async {
      const me = 'GET v1/me', places = 'GET v1/locations';
      final app = WholeApp(tester);
      app.phone.keepAccount();
      if (prepared) app.phone.profiles.add('$account/device-a/frankfurt-01/wg');
      final off = app.server.refusal(522, 'http_522');
      app.server.latency
        ..[me] = const Duration(seconds: 15)
        ..[places] = const Duration(seconds: 15);
      app.refuse(
        Refusal.lasting('api:$me', off),
        Refusal.lasting('api:$places', off),
      );
      app.open();
      await tester.pumpWidget(
        FuzeVpnApp(controller: app.controller, autoInitialize: false),
      );
      unawaited(app.controller.initialize());
      final retry = find.byKey(const ValueKey('retry-account-restoration'));
      final connect = find.byKey(const ValueKey('restoration-connect-vpn'));
      int? retryAt;
      final offeredAt = <int>[];
      for (var second = 1; second <= 60 && retryAt == null; second++) {
        await tester.pump(const Duration(seconds: 1));
        await tester.pump();
        if (connect.evaluate().isNotEmpty) offeredAt.add(second);
        if (retry.evaluate().isNotEmpty &&
            tester.widget<FilledButton>(retry).onPressed != null) {
          retryAt = second;
        }
      }
      final sent = asked(app, 'api:$me');
      await tester.pumpWidget(const SizedBox());
      await app.close();
      expect(retryAt, 15);
      expect(sent, 1);
      expect(offeredAt, [
        if (prepared)
          for (var second = 5; second < 15; second++) second,
      ]);
    });
  }

  testWidgets('a key refused right after a move is replaced', (tester) async {
    final app = WholeApp(tester);
    app.phone.keepAccount(profiles: {'wireguard', 'openvpn'});
    app.phone
      ..choices['Protocol'] = 'openvpn'
      ..identities.add('$account/ovpn')
      ..certificate = true;
    await app.start();
    app.server.revokedKeys.add(wireGuardKey);
    final paris = app.controller.locations.singleWhere(
      (location) => location.id == 'paris-01',
    );
    await app.play(() => app.controller.changeLocationAndConnect(paris));
    final (phase, notice) = (
      app.controller.tunnelState.phase,
      app.controller.notice,
    );
    await app.close();
    expect((phase, notice), (VpnRuntimePhase.connected, null));
  });

  testWidgets('the restoration page offers no stop while one is ending', (
    tester,
  ) async {
    final app = WholeApp(tester);
    app.phone.keepAccount();
    app.phone.tunnel = app.phone.connectedAt('frankfurt-01', 'wireguard');
    app.server.unreachable = true;
    app.open();
    await app.play(() => app.controller.initialize());
    await tester.pumpWidget(
      FuzeVpnApp(controller: app.controller, autoInitialize: false),
    );
    await tester.pump(const Duration(seconds: 1));
    final button = find.byKey(const ValueKey('restoration-disconnect-vpn'));
    bool offered() => tester.widget<OutlinedButton>(button).onPressed != null;
    // The state read after the stop is asked for again 150 ms later.
    app.refuse(Refusal('phone:getState', 1, 'secure_storage_read_failed'));
    await tester.ensureVisible(button);
    await tester.tap(button);
    await tester.pump(const Duration(milliseconds: 20));
    await tester.pump(const Duration(milliseconds: 20));
    // The tile starts the VPN again meanwhile.
    app.phone.show(app.phone.connectedAt('frankfurt-01', 'wireguard'));
    await tester.pump(const Duration(milliseconds: 20));
    await tester.pump(const Duration(milliseconds: 20));
    final ending = (app.controller.isDisconnecting, offered());
    await tester.pump(const Duration(seconds: 2));
    await tester.pump(const Duration(seconds: 1));
    final over = (app.controller.isDisconnecting, offered());
    await tester.pumpWidget(const SizedBox.shrink());
    await app.close();
    expect((ending, over), ((true, false), (false, true)));
  });

  // The server waits eight seconds for its node before it says so.
  testWidgets('a refusal the server names is asked again however long it took', (
    tester,
  ) async {
    const creation = 'POST v1/devices/:id/profiles/openvpn';
    final app = WholeApp(tester);
    app.phone
      ..keepAccount()
      ..choices['Protocol'] = 'openvpn';
    await app.start();
    app.server.latency[creation] = const Duration(seconds: 8);
    app.refuse(
      Refusal(
        'api:$creation',
        1,
        app.server.refusal(409, 'openvpn_operation_pending', after: 2),
        times: 2,
      ),
    );
    expect(await timeToConnect(app), const Duration(seconds: 28));
    expect(app.controller.isConnected, isTrue);
    expect(asked(app, 'api:$creation'), 3);
    await app.close();
  });

  group('the locations refused for a moment', () {
    const places = 'api:GET v1/locations';
    for (final (kind, status, after) in [
      ('429 for 2 s', 429, 2),
      ('503 for 2 s', 503, 2),
      ('503', 503, null),
    ]) {
      testWidgets('are there at launch ($kind)', (tester) async {
        final app = WholeApp(tester);
        app.phone.keepAccount();
        app.refuse(
          Refusal.lasting(
            places,
            app.server.refusal(status, 'unavailable', after: after),
          ),
        );
        app.open();
        unawaited(app.controller.initialize());
        await tester.pump(const Duration(seconds: 1));
        app.refuse(null);
        await tester.pump(const Duration(seconds: 10));
        expect(app.controller.canShowHome, isTrue);
        expect(app.controller.locations, isNotEmpty);
        expect(app.controller.notice, isNull);
        await app.close();
      });
    }

    testWidgets('are asked for no more once the user signed out', (
      tester,
    ) async {
      final app = WholeApp(tester);
      app.phone.keepAccount();
      await app.start();
      app.refuse(
        Refusal(places, 1, app.server.refusal(429, 'rate_limited', after: 4)),
      );
      final refreshing = app.controller.refreshLocations();
      await tester.pump(const Duration(milliseconds: 100));
      expect(asked(app, places), 1);
      await app.play(app.controller.signOut);
      await app.play(() => refreshing);
      expect(app.controller.notice, isNull);
      expect(asked(app, places), 1);
      await app.close();
    });
  });
}
