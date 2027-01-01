import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/device_profile.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/core/repositories.dart';
import 'package:fuzevpn_android/core/stealth.dart';
import 'package:fuzevpn_android/features/home/home_shell.dart';
import 'package:fuzevpn_android/l10n/app_copy.dart';
import 'package:fuzevpn_android/native_vpn_bridge.dart';

import '../support/television_reading.dart';

// A refused or failed connection says why where the user looks: in the status
// card, without scrolling. The detailed notice, below the card, fell under the
// edge of common phones and of televisions, and the button seemed to do
// nothing. Measured with the real fonts, the status and navigation bars.
void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    for (final (String family, List<String> files) in const [
      ('Archivo', ['assets/fonts/Archivo-Variable.ttf']),
      ('Google Sans', ['assets/fonts/GoogleSans-Variable.ttf']),
      (
        'IBM Plex Mono',
        [
          'assets/fonts/IBMPlexMono-Regular.ttf',
          'assets/fonts/IBMPlexMono-SemiBold.ttf',
        ],
      ),
      ('MaterialIcons', ['fonts/MaterialIcons-Regular.otf']),
    ]) {
      final FontLoader loader = FontLoader(family);
      for (final String file in files) {
        loader.addFont(rootBundle.load(file));
      }
      await loader.load();
    }
  });

  for (final _Screen screen in _screens) {
    for (final double scale in const [1, 2]) {
      for (final _Cause cause in _causes) {
        _reasonTest(
          '$screen, text at ${(scale * 100).round()} %: ${cause.name} is read '
          'without scrolling',
          screen,
          scale,
          cause,
          (tester, h) async {
            await _askConnection(tester);
            expect(h.controller.notice, isNotNull);
            final report = _whereIsTheReason(tester, h.controller, cause);
            expect(report.reason, isTrue, reason: report.text);
            // At the usual size nothing moves the page, and the button stays
            // in sight. Enlarged, the reason comes first, and the button with
            // it when the screen has room for both.
            if (scale == 1) {
              expect(_page(tester).pixels, 0);
              expect(report.button, isTrue, reason: report.text);
            } else if (report.fits) {
              expect(report.button, isTrue, reason: report.text);
            }
            if (screen.television) {
              // OK still presses the button, and the user sees it.
              expect(focusIsIn(_mainAction), isTrue);
              if (scale == 1 || report.fits) {
                expect(focusIsHidden(tester), isFalse);
              }
            }
          },
        );
      }
    }
  }

  const _Screen phone = _Screen('360x800', 360, 800);
  const _Screen tall = _Screen('412x1500', 412, 1500);
  final _Cause offline = _causes.firstWhere(
    (cause) => cause.name == 'a missing network',
  );
  final _Cause none = _Cause('nothing', (_) {});
  String copy(WidgetTester tester, String key, [String? code]) => tester
      .element(find.byType(ConnectionPage, skipOffstage: false))
      .copy(key, arguments: {'code': ?code});
  Finder inCard(String text) =>
      find.descendant(of: find.byType(TunnelHero), matching: find.text(text));

  // Android 16 VM, 26/12/2026: updated with its VPN on, the app had no network
  // left until the device restarted, and only offered to try again.
  group('a network that Android keeps from the app since its update', () {
    const String advice = 'network.cutByUpdate';
    VpnRuntimeState failed(String code) =>
        VpnRuntimeState.fromWire({'status': 'error', 'message_code': code});

    _reasonTest('is told whatever the failure it causes', phone, 1, none, (
      tester,
      h,
    ) async {
      h.tunnel.networkCut = true;
      // The API, with what the state of the networks makes of its failure.
      for (final reachability in NetworkReachability.values) {
        h.tunnel.reachability = reachability;
        h.api.connectionFailure = const ApiNetworkException();
        await _askConnection(tester);
        expect(
          h.controller.notice?.messageKey,
          advice,
          reason: '$reachability',
        );
        expect(h.controller.connectionFailure, same(h.controller.notice));
      }
      // Native code: a start of its own, the tile's, or Android's.
      for (final code in [
        'wireguard_handshake_timeout',
        'stealth_handshake_timeout',
        'openvpn_connection_timeout',
        'openvpn_reconnect_required',
      ]) {
        h.tunnel.emit(const VpnRuntimeState(phase: VpnRuntimePhase.connecting));
        await tester.pumpAndSettle();
        h.tunnel.emit(failed(code));
        await tester.pumpAndSettle();
        expect(h.controller.notice?.messageKey, advice, reason: code);
        expect(h.controller.notice?.diagnosticCode, contains(code));
      }
      // The start asked here, whose server stays silent.
      h.api.connectionFailure = null;
      h.tunnel.startFailure = const NativeVpnException(
        'wireguard_handshake_timeout',
      );
      await _askConnection(tester);
      expect(h.controller.notice?.messageKey, advice);
      expect(h.controller.connectionFailure, same(h.controller.notice));
    });

    _reasonTest('never hides another cause', phone, 1, none, (tester, h) async {
      h.tunnel.networkCut = true;
      h.api.connectionFailure = const ApiException(
        statusCode: 409,
        errorCode: 'server_full',
      );
      await _askConnection(tester);
      expect(h.controller.notice?.messageKey, isNot(advice));
      for (final code in ['network_unavailable', 'tunnel_start_failed']) {
        h.tunnel.emit(const VpnRuntimeState(phase: VpnRuntimePhase.connecting));
        await tester.pumpAndSettle();
        h.tunnel.emit(failed(code));
        await tester.pumpAndSettle();
        expect(h.controller.notice?.messageKey, isNot(advice), reason: code);
      }
      expect(h.tunnel.cutsAsked, 0);
    });

    _reasonTest(
      'is not told without it, nor after another notice',
      phone,
      1,
      none,
      (tester, h) async {
        h.api.connectionFailure = const ApiNetworkException();
        await _askConnection(tester);
        expect(h.tunnel.cutsAsked, greaterThan(0));
        expect(h.controller.notice?.messageKey, isNot(advice));
        // Its answer comes once the user has closed the message it was about.
        h.tunnel
          ..networkCut = true
          ..cutAsked = Completer<void>();
        await _askConnection(tester);
        h.controller.clearNotice();
        h.tunnel.cutAsked!.complete();
        await tester.pumpAndSettle();
        expect(h.controller.notice, isNull);
      },
    );

    _reasonTest('is withdrawn by a tunnel that connects', phone, 1, none, (
      tester,
      h,
    ) async {
      h.tunnel.networkCut = true;
      h.api.connectionFailure = const ApiNetworkException();
      await _askConnection(tester);
      expect(h.controller.notice?.messageKey, advice);
      h.tunnel.emit(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
        ),
      );
      await tester.pump();
      expect(h.controller.notice, isNull);
    });

    // A network that lets nothing through, then another one: the app answers
    // again, no tunnel is needed to know it.
    _reasonTest('is withdrawn as soon as the API answers', phone, 1, none, (
      tester,
      h,
    ) async {
      h.tunnel.networkCut = true;
      h.api.connectionFailure = const ApiNetworkException();
      await _askConnection(tester);
      expect(h.controller.notice?.messageKey, advice);
      h.answered.value = true;
      await tester.pump();
      // Why the connection failed is still said, in its own words.
      expect(h.controller.connectionFailure, isNotNull);
      expect(h.controller.notice?.messageKey, isNot(advice));
      // What native code said just before no longer counts.
      await _askConnection(tester);
      expect(h.controller.notice?.messageKey, isNot(advice));
    });
  });

  for (final double scale in const [1, 2]) {
    _reasonTest(
      'a location change refused by the network says why at the top of the '
      'connection page, text at ${(scale * 100).round()} %',
      phone,
      scale,
      offline,
      (tester, h) async {
        await tester.tap(find.byIcon(Icons.location_on_outlined).last);
        await tester.pumpAndSettle();
        await _changeToParis(tester);
        expect(find.byType(ConnectionPage).hitTestable(), findsOneWidget);
        expect(h.api.registrations, 1);
        final report = _whereIsTheReason(tester, h.controller, offline);
        expect(report.reason, isTrue, reason: report.text);
        expect(report.button, isTrue, reason: report.text);
      },
    );
  }

  // The page comes back to its top, and the same refusal is another one to
  // read: enlarged, the page has to go to it again.
  for (final _Screen screen in [phone, _screens[4]]) {
    for (final _Cause cause in [_causes.first, offline]) {
      _reasonTest(
        '$screen, text at 200 %: a second change refused for ${cause.name} is '
        'read as the first',
        screen,
        2,
        cause,
        (tester, h) async {
          for (final String location in ['paris-01', 'frankfurt-01']) {
            await tester.tap(find.byIcon(Icons.location_on_outlined).last);
            await tester.pumpAndSettle();
            await _changeTo(tester, location);
            expect(find.byType(ConnectionPage).hitTestable(), findsOneWidget);
            final report = _whereIsTheReason(tester, h.controller, cause);
            expect(report.reason, isTrue, reason: '$location: ${report.text}');
          }
        },
      );
    }
  }

  _reasonTest(
    'a change refused before the tunnel stops says why, under « Connecté »',
    phone,
    1,
    none,
    (tester, h) async {
      h.tunnel.emit(_connected);
      await tester.pumpAndSettle();
      h.api.profile = _noPlan;
      await h.controller.refreshGuestAccount();
      await tester.pumpAndSettle();
      await tester.tap(find.byIcon(Icons.location_on_outlined).last);
      await tester.pumpAndSettle();
      await _changeToParis(tester);
      // Nothing was stopped: the card still says that the VPN runs.
      expect(h.tunnel.stops, 0);
      expect(inCard(copy(tester, 'status.connected')), findsOneWidget);
      expect(inCard(copy(tester, 'status.connectedDetail')), findsOneWidget);
      final zone = _shownZone(tester);
      final reason = tester.getRect(
        inCard(copy(tester, 'guest.premiumRequired')),
      );
      expect(reason.bottom, lessThanOrEqualTo(zone.bottom));
      expect(reason.top, greaterThanOrEqualTo(zone.top));
      // The counters of the running tunnel leave it in place.
      h.tunnel.emit(_connected);
      await tester.pumpAndSettle();
      expect(inCard(copy(tester, 'guest.premiumRequired')), findsOneWidget);
    },
  );

  // A location is often changed because its tunnel no longer answers: the
  // change refused then, or what keeps the tunnel from coming back, is said
  // beside the state of the recovery, which goes on.
  for (final _Screen screen in [
    _screens.first,
    _screens.firstWhere((_Screen screen) => screen.television),
  ]) {
    for (final (String what, String code, String text) in const [
      (
        'a change refused while the VPN reconnects',
        'wireguard_waiting_network',
        'guest.premiumRequired',
      ),
      (
        'a stealth recovery without entries',
        'stealth_recovery_stalled',
        'notice.native.message',
      ),
    ]) {
      _reasonTest(
        '$screen: $what says why, beside its state',
        screen,
        1,
        none,
        (tester, h) async {
          final recovery = VpnRuntimeState(
            phase: VpnRuntimePhase.connecting,
            protocol: VpnProtocol.wireGuard,
            locationId: 'frankfurt-01',
            messageCode: code,
          );
          h.tunnel.emit(_connected);
          await tester.pumpAndSettle();
          h.tunnel.emit(recovery);
          await tester.pumpAndSettle();
          expect(h.controller.tunnelState.isReconnecting, isTrue);
          if (code == 'wireguard_waiting_network') {
            expect(h.controller.connectionFailure, isNull);
            h.api.profile = _noPlan;
            await h.controller.refreshGuestAccount();
            await h.controller.changeLocationAndConnect(
              h.controller.locations.last,
            );
            await tester.pumpAndSettle();
          }
          expect(h.tunnel.stops, 0);
          final String state = copy(
            tester,
            code == 'wireguard_waiting_network'
                ? 'status.waitingNetwork'
                : 'status.reconnecting',
          );
          final Rect zone = _shownZone(tester);
          for (final Finder shown in [
            inCard(state),
            inCard(copy(tester, text, 'stealth_entries_unavailable')),
            find.widgetWithText(FilledButton, copy(tester, 'action.cancel')),
          ]) {
            expect(shown, findsOneWidget);
            final Rect rect = tester.getRect(shown);
            expect(rect.top, greaterThanOrEqualTo(zone.top));
            expect(rect.bottom, lessThanOrEqualTo(zone.bottom));
          }
          // The next sample of the same recovery keeps it; its end takes it
          // away with the recovery it explained.
          h.tunnel.emit(recovery);
          await tester.pumpAndSettle();
          expect(h.controller.connectionFailure, isNotNull);
          if (code == 'stealth_recovery_stalled') {
            h.tunnel.emit(_connected);
            await tester.pumpAndSettle();
            expect(h.controller.connectionFailure, isNull);
            expect(inCard(copy(tester, 'status.connected')), findsOneWidget);
          }
        },
      );
    }
  }

  _reasonTest(
    'an error of the tunnel itself says why, with the traffic left '
    'unprotected',
    phone,
    1,
    none,
    (tester, h) async {
      h.tunnel.emit(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.error,
          protocol: VpnProtocol.wireGuard,
          messageCode: 'wireguard_handshake_timeout',
          noTunnelLeft: true,
        ),
      );
      await tester.pumpAndSettle();
      expect(
        inCard(
          copy(tester, 'notice.native.message', 'wireguard_handshake_timeout'),
        ).hitTestable(),
        findsOneWidget,
      );
      expect(
        inCard(copy(tester, 'status.unprotectedDetail')).hitTestable(),
        findsOneWidget,
      );
      expect(_mainAction.hitTestable(), findsOneWidget);
    },
  );

  // Two errors have their own cause in the card. The next attempt can fail for
  // another reason, which that cause must neither hide nor contradict.
  for (final (String code, String detail) in const [
    ('tun_permission_revoked', 'status.vpnRevokedDetail'),
    ('vpn_permission_other_vpn', 'status.otherVpnDetail'),
  ]) {
    _reasonTest(
      'a new refusal takes the place of the cause of the last error ($code)',
      _screens.first,
      1,
      offline,
      (tester, h) async {
        h.tunnel.emit(
          VpnRuntimeState(
            phase: VpnRuntimePhase.error,
            messageCode: code,
            noTunnelLeft: true,
          ),
        );
        await tester.pumpAndSettle();
        expect(inCard(copy(tester, detail)), findsOneWidget);
        await _askConnection(tester);
        final report = _whereIsTheReason(tester, h.controller, offline);
        expect(report.reason, isTrue, reason: report.text);
        expect(report.button, isTrue, reason: report.text);
        expect(
          inCard(copy(tester, 'notice.api.message', 'network_offline')),
          findsOneWidget,
        );
        expect(inCard(copy(tester, detail)), findsNothing);
      },
    );
  }

  _reasonTest(
    'the reason is announced once, by the status card',
    tall,
    1,
    offline,
    (tester, h) async {
      final SemanticsHandle semantics = tester.ensureSemantics();
      final String title = copy(tester, 'notice.api.title', 'network_offline');
      final String text = copy(tester, 'notice.api.message', 'network_offline');
      final String state = copy(tester, 'status.idle');
      List<String> announced() => [
        for (final node in tester.semantics.simulatedAccessibilityTraversal())
          if (node.getSemanticsData().flagsCollection.isLiveRegion &&
              (node.label.contains(state) || node.label.contains(text)))
            node.label,
      ];
      expect(announced(), ['$state\n${copy(tester, 'status.idleDetail')}']);
      await _askConnection(tester);
      // The detailed notice is on this tall screen too, and says it again:
      // only to who reads it.
      expect(find.text(text).hitTestable(), findsNWidgets(2));
      expect(announced(), ['$state\n$title\n$text']);
      semantics.dispose();
    },
  );

  _reasonTest(
    'closing the notice, or a new attempt, takes the reason away',
    tall,
    1,
    offline,
    (tester, h) async {
      final String text = copy(tester, 'notice.api.message', 'network_offline');
      final String rest = copy(tester, 'status.idleDetail');
      await _askConnection(tester);
      expect(inCard(text), findsOneWidget);
      expect(inCard(rest), findsNothing);
      await tester.tap(find.byTooltip(copy(tester, 'notice.close')));
      await tester.pumpAndSettle();
      expect(inCard(text), findsNothing);
      expect(inCard(rest), findsOneWidget);

      await _askConnection(tester);
      expect(inCard(text), findsOneWidget);
      h.tunnel.permissionAsked = Completer<void>();
      h.api.connectionFailure = null;
      h.tunnel.startFailure = const NativeVpnException(
        'wireguard_handshake_timeout',
      );
      await tester.tap(find.text('Se connecter'));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 300));
      expect(find.text(text), findsNothing);
      expect(inCard(copy(tester, 'status.preparingDetail')), findsOneWidget);
      h.tunnel.permissionAsked!.complete();
      await tester.pumpAndSettle();
      expect(
        inCard(
          copy(tester, 'notice.native.message', 'wireguard_handshake_timeout'),
        ),
        findsOneWidget,
      );
    },
  );

  for (final _Screen screen in [_screens.first, phone, _screens.last]) {
    _reasonTest(
      '$screen: a subscription obtained after the refusal is no longer asked '
      'for',
      screen,
      1,
      _causes.first,
      (tester, h) async {
        await _askConnection(tester);
        final String premium = copy(tester, 'guest.premiumRequired');
        final String advice = copy(tester, 'status.idleDetail');
        expect(inCard(premium), findsOneWidget);
        expect(inCard(advice), findsNothing);
        h.api.profile = _profile;
        await h.controller.refreshGuestAccount();
        await tester.pumpAndSettle();
        expect(find.text(premium, skipOffstage: false), findsNothing);
        final Rect zone = _shownZone(tester);
        for (final Finder shown in [inCard(advice), _mainAction]) {
          final Rect rect = tester.getRect(shown);
          expect(rect.top, greaterThanOrEqualTo(zone.top));
          expect(rect.bottom, lessThanOrEqualTo(zone.bottom));
        }
      },
    );
  }

  _reasonTest('a cancelled attempt leaves no reason', phone, 1, none, (
    tester,
    h,
  ) async {
    h.tunnel.permissionAsked = Completer<void>();
    await tester.tap(find.text('Se connecter'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    await tester.tap(find.text(copy(tester, 'action.cancel')));
    await tester.pumpAndSettle();
    h.tunnel.permission = false;
    h.tunnel.permissionAsked!.complete();
    await tester.pumpAndSettle();
    expect(h.controller.notice, isNull);
    expect(inCard(copy(tester, 'status.idleDetail')), findsOneWidget);
  });

  // The tile asks for no subscription here: its own start, whatever becomes of
  // it, leaves nothing that would keep the next refusal from being read.
  for (final _Screen screen in [_screens.first, phone, _screens.last]) {
    for (final (String what, List<VpnRuntimeState> states)
        in <(String, List<VpnRuntimeState>)>[
          ('fails', const [_silentServer]),
          (
            'is stopped',
            const [_connected, VpnRuntimeState(phase: VpnRuntimePhase.idle)],
          ),
          (
            'is cancelled',
            const [VpnRuntimeState(phase: VpnRuntimePhase.idle)],
          ),
        ]) {
      _reasonTest(
        '$screen: a start from the tile that $what leaves the next refusal '
        'readable',
        screen,
        1,
        _causes.first,
        (tester, h) async {
          final String premium = copy(tester, 'guest.premiumRequired');
          await _askConnection(tester);
          expect(inCard(premium), findsOneWidget);
          for (final state in [_tileStart, ...states]) {
            h.tunnel.emit(state);
            await tester.pump(const Duration(seconds: 1));
          }
          await tester.pumpAndSettle();
          expect(inCard(premium), findsNothing);
          await _askConnection(tester);
          final report = _whereIsTheReason(tester, h.controller, _causes.first);
          expect(report.reason, isTrue, reason: report.text);
          expect(report.button, isTrue, reason: report.text);
        },
      );
    }

    _reasonTest(
      '$screen: a start from the tile says why it failed, after a refusal in '
      'the app',
      screen,
      1,
      offline,
      (tester, h) async {
        await _askConnection(tester);
        h.tunnel.emit(_tileStart);
        await tester.pump(const Duration(seconds: 1));
        h.tunnel.emit(_silentServer);
        await tester.pumpAndSettle();
        expect(
          h.controller.notice?.arguments['code'],
          _silentServer.messageCode,
        );
        final report = _whereIsTheReason(tester, h.controller, _causes.last);
        expect(report.reason, isTrue, reason: report.text);
        expect(report.button, isTrue, reason: report.text);
      },
    );
  }

  _reasonTest(
    'what is told after Cancel is not the reason of the attempt that ends late',
    phone,
    1,
    none,
    (tester, h) async {
      h.api.registration = Completer<void>();
      await _askConnection(tester, settle: false);
      await tester.pump(const Duration(milliseconds: 300));
      await tester.tap(find.text(copy(tester, 'action.cancel')));
      await tester.pumpAndSettle();
      h.api.catalogueFailure = const ApiException(
        statusCode: 503,
        errorCode: 'internal_error',
      );
      await _refreshLocations(tester, h);
      h.api.registration!.complete();
      await tester.pumpAndSettle();
      expect(h.controller.notice?.arguments['code'], 'internal_error');
      expect(
        inCard(copy(tester, 'notice.api.message', 'internal_error')),
        findsNothing,
      );
      expect(inCard(copy(tester, 'status.idleDetail')), findsOneWidget);
    },
  );

  _reasonTest(
    'a tunnel started from the tile ends the reason of the refused start',
    tall,
    1,
    offline,
    (tester, h) async {
      final String text = copy(tester, 'notice.api.message', 'network_offline');
      await _askConnection(tester);
      expect(inCard(text), findsOneWidget);
      h.tunnel.emit(
        const VpnRuntimeState(
          phase: VpnRuntimePhase.connecting,
          protocol: VpnProtocol.wireGuard,
        ),
      );
      await tester.pump();
      h.tunnel.emit(_connected);
      await tester.pumpAndSettle();
      expect(inCard(text), findsNothing);
      h.tunnel.emit(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
      await tester.pumpAndSettle();
      expect(inCard(text), findsNothing);
      expect(inCard(copy(tester, 'status.idleDetail')), findsOneWidget);
    },
  );

  _reasonTest(
    'a notice about something else is not the reason of a connection',
    tall,
    1,
    none,
    (tester, h) async {
      final SemanticsHandle semantics = tester.ensureSemantics();
      h.api.catalogueFailure = const ApiException(
        statusCode: 503,
        errorCode: 'internal_error',
      );
      await _refreshLocations(tester, h);
      await tester.pumpAndSettle();
      final AppNotice shown = h.controller.notice!;
      final String text = tester
          .element(find.byType(ConnectionPage))
          .copy(shown.messageKey, arguments: shown.arguments);
      expect(find.text(text), findsOneWidget);
      expect(inCard(text), findsNothing);
      expect(inCard(copy(tester, 'status.idleDetail')), findsOneWidget);
      // Its own notice then announces it.
      expect(
        tester
            .getSemantics(find.text(text))
            .getSemanticsData()
            .flagsCollection
            .isLiveRegion,
        isTrue,
      );
      semantics.dispose();
    },
  );

  _reasonTest(
    'who went on reading below the button is not brought back',
    phone,
    2,
    offline,
    (tester, h) async {
      h.tunnel.permissionAsked = Completer<void>();
      h.api.registration = Completer<void>();
      await _askConnection(tester, settle: false);
      // The status card is still built, its button well above the page shown.
      final ScrollPosition page = _page(tester);
      final Finder cancel = find.text(copy(tester, 'action.cancel'));
      page.jumpTo(
        page.pixels +
            tester.getRect(cancel).bottom -
            _shownZone(tester).top +
            200,
      );
      await tester.pump();
      final double reading = page.pixels;
      expect(find.byType(TunnelHero, skipOffstage: false), findsOneWidget);
      h.tunnel.permissionAsked!.complete();
      h.api.registration!.complete();
      await tester.pumpAndSettle();
      expect(h.controller.connectionFailure, isNotNull);
      expect(page.pixels, reading);
    },
  );
}

ScrollPosition _page(WidgetTester tester) => tester
    .state<ScrollableState>(
      find
          .descendant(
            of: find.byType(ConnectionPage),
            matching: find.byType(Scrollable),
          )
          .first,
    )
    .position;

Future<void> _changeToParis(WidgetTester tester) =>
    _changeTo(tester, 'paris-01');

Future<void> _changeTo(WidgetTester tester, String location) async {
  final Finder search = find.byKey(const ValueKey('locations-search'));
  if (search.evaluate().isEmpty) {
    await tester.scrollUntilVisible(
      search,
      -100,
      scrollable: find
          .descendant(
            of: find.byType(LocationsPage),
            matching: find.byType(Scrollable),
          )
          .first,
    );
    await tester.pumpAndSettle();
  }
  await tester.enterText(search, location.split('-').first);
  await tester.pumpAndSettle();
  final row = find.byKey(ValueKey('select-location-$location'));
  await tester.scrollUntilVisible(
    row,
    100,
    scrollable: find
        .descendant(
          of: find.byType(LocationsPage),
          matching: find.byType(Scrollable),
        )
        .first,
  );
  await Scrollable.ensureVisible(tester.element(row), alignment: .5);
  await tester.pumpAndSettle();
  await tester.tap(row);
  await tester.pumpAndSettle();
  await tester.tap(find.byKey(const ValueKey('location-change-confirm')));
  await tester.pumpAndSettle();
}

const _connected = VpnRuntimeState(
  phase: VpnRuntimePhase.connected,
  protocol: VpnProtocol.wireGuard,
  locationId: 'frankfurt-01',
  locationName: 'Frankfurt 01',
);

const _tileStart = VpnRuntimeState(
  phase: VpnRuntimePhase.connecting,
  protocol: VpnProtocol.wireGuard,
);

/// No server answered, and Android keeps the VPN host of that start.
const _silentServer = VpnRuntimeState(
  phase: VpnRuntimePhase.error,
  protocol: VpnProtocol.wireGuard,
  messageCode: 'wireguard_handshake_timeout',
  noTunnelLeft: true,
  hostWithoutTunnel: true,
);

class _Screen {
  const _Screen(
    this.name,
    this.width,
    this.height, {
    this.top = 24,
    this.bottom = 24,
    this.television = false,
  });
  final String name;
  final double width;
  final double height;
  final double top;
  final double bottom;
  final bool television;
  @override
  String toString() => name;
}

const _screens = <_Screen>[
  _Screen('360x640', 360, 640),
  _Screen('360x640 with three buttons', 360, 640, bottom: 48),
  _Screen('360x800', 360, 800),
  _Screen('360x800 with three buttons', 360, 800, bottom: 48),
  _Screen('411x860', 411, 860),
  _Screen('TV 960x540', 960, 540, top: 0, bottom: 0, television: true),
];

class _Cause {
  const _Cause(this.name, this.prepare, {this.detail});
  final String name;
  final void Function(_ReasonFixture h) prepare;

  /// The detail of the status card that already gives this cause.
  final String? detail;
}

final _causes = <_Cause>[
  _Cause('a missing subscription', (h) => h.api.profile = _noPlan),
  _Cause('a missing network', (h) {
    h.api.connectionFailure = const ApiNetworkException();
    h.tunnel.reachability = NetworkReachability.offline;
  }),
  _Cause(
    'a full server',
    (h) => h.api.connectionFailure = const ApiException(
      statusCode: 409,
      errorCode: 'server_full',
    ),
  ),
  _Cause('a refused permission', (h) => h.tunnel.permission = false),
  _Cause('the VPN of another app', (h) {
    h.tunnel.permission = false;
    h.tunnel.refusal = 'vpn_permission_other_vpn';
  }, detail: 'status.otherVpnDetail'),
  _Cause(
    'a silent server',
    (h) => h.tunnel.startFailure = const NativeVpnException(
      'wireguard_handshake_timeout',
    ),
  ),
  _Cause('a network Android keeps from the app since its update', (h) {
    h.tunnel
      ..networkCut = true
      ..startFailure = const NativeVpnException('wireguard_handshake_timeout');
  }),
];

/// Refused by the server, which is asked twice more before anything is told.
Future<void> _refreshLocations(WidgetTester tester, _ReasonFixture h) async {
  final refreshed = h.controller.refreshLocations();
  await tester.pump(const Duration(seconds: 2));
  await refreshed;
}

Future<void> _askConnection(WidgetTester tester, {bool settle = true}) async {
  final Finder button = find.text('Se connecter');
  if (DeviceProfile.of(tester.element(button)).television) {
    // Enlarged text puts the button under the edge: the arrow goes to it.
    for (var press = 0; press < 40 && !focusIsIn(_mainAction); press++) {
      await tester.sendKeyEvent(LogicalKeyboardKey.arrowDown);
      await tester.pumpAndSettle();
    }
    expect(focusIsIn(_mainAction), isTrue);
    await tester.sendKeyEvent(LogicalKeyboardKey.select);
  } else {
    // Enlarged text puts the button under the edge: the user goes to it.
    await Scrollable.ensureVisible(
      tester.element(_mainAction),
      alignmentPolicy: ScrollPositionAlignmentPolicy.keepVisibleAtEnd,
    );
    await tester.pumpAndSettle();
    await tester.tap(button);
  }
  await tester.pump();
  if (settle) await tester.pumpAndSettle();
}

final Finder _mainAction = find.ancestor(
  of: find.text('Se connecter', skipOffstage: false),
  matching: find.byWidgetPredicate(
    (Widget widget) => widget is FilledButton,
    skipOffstage: false,
  ),
);

/// The zone the connection page shows, under the status bar and above the
/// navigation of the app and of Android.
Rect _shownZone(WidgetTester tester) => shownArea(
  tester,
  find
      .descendant(
        of: find.byType(TunnelHero, skipOffstage: false),
        matching: find.byType(Column, skipOffstage: false),
        skipOffstage: false,
      )
      .evaluate()
      .first,
);

({bool reason, bool button, bool fits, String text}) _whereIsTheReason(
  WidgetTester tester,
  VpnAppController controller,
  _Cause cause,
) {
  final AppNotice notice = controller.notice!;
  final BuildContext context = tester.element(find.byType(ConnectionPage));
  final Rect zone = _shownZone(tester);
  final List<String> places = <String>[];
  double? first;
  bool seen(String text) {
    final List<Rect> rects = [
      for (final Element element
          in find
              .descendant(
                of: find.byType(ConnectionPage),
                matching: find.text(text, skipOffstage: false),
                skipOffstage: false,
              )
              .evaluate())
        MatrixUtils.transformRect(
          element.renderObject!.getTransformTo(null),
          Offset.zero & element.size!,
        ),
    ];
    places.add('${rects.map((r) => '${r.top.round()}..${r.bottom.round()}')}');
    if (rects.isNotEmpty) first ??= rects.first.top;
    return rects.any(
      (Rect rect) => rect.top >= zone.top && rect.bottom <= zone.bottom,
    );
  }

  final bool reason = cause.detail == null
      ? [
          seen(context.copy(notice.titleKey, arguments: notice.arguments)),
          seen(context.copy(notice.messageKey, arguments: notice.arguments)),
        ].every((bool whole) => whole)
      : seen(context.copy(cause.detail!));
  final Rect button = tester.getRect(_mainAction);
  return (
    reason: reason,
    // With the space the page keeps around them.
    fits: first != null && button.bottom - first! + 16 <= zone.height,
    button: button.top >= zone.top && button.bottom <= zone.bottom,
    text:
        'texts ${places.join(', ')}, button ${button.top.round()}..'
        '${button.bottom.round()}, zone ${zone.top.round()}..'
        '${zone.bottom.round()}',
  );
}

void _reasonTest(
  String description,
  _Screen screen,
  double scale,
  _Cause cause,
  Future<void> Function(WidgetTester tester, _ReasonFixture fixture) body,
) {
  testWidgets(description, (tester) async {
    const double ratio = 2;
    tester.view.devicePixelRatio = ratio;
    tester.view.physicalSize = Size(screen.width, screen.height) * ratio;
    final padding = FakeViewPadding(
      top: screen.top * ratio,
      bottom: screen.bottom * ratio,
    );
    tester.view.padding = padding;
    tester.view.viewPadding = padding;
    addTearDown(tester.view.reset);
    tester.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    final fixture = _ReasonFixture();
    cause.prepare(fixture);
    try {
      await fixture.controller.initialize();
      await tester.pumpWidget(
        FuzeVpnApp(
          controller: fixture.controller,
          autoInitialize: false,
          device: screen.television
              ? const DeviceProfile(television: true)
              : DeviceProfile.handheld,
        ),
      );
      await tester.pumpAndSettle();
      await body(tester, fixture);
      expect(tester.takeException(), isNull);
    } finally {
      await tester.pumpWidget(const SizedBox.shrink());
      await fixture.dispose();
    }
  });
}

const _profile = UserProfile(
  userId: 'reason-user',
  email: 'user@example.test',
  firstName: 'Test',
  lastName: '',
  phone: '',
  addressLine1: '',
  addressLine2: '',
  postalCode: '',
  city: '',
  countryCode: 'FR',
);

final _noPlan = UserProfile.fromJson(const <String, dynamic>{
  'user_id': 'reason-user',
  'email': 'user@example.test',
  'first_name': 'Test',
  'last_name': '',
  'phone': '',
  'address_line1': '',
  'address_line2': '',
  'postal_code': '',
  'city': '',
  'country_code': 'FR',
  'email_verified': true,
  'identity_kind': 'registered',
  'profile_redacted': false,
  'can_claim_account': false,
  'can_use_vpn': false,
  'can_manage_account': true,
});

const _locations = [
  Location(
    id: 'frankfurt-01',
    city: 'Francfort',
    countryCode: 'DE',
    displayName: 'Frankfurt 01',
    supportedProtocols: {VpnProtocol.wireGuard, VpnProtocol.openVpn},
  ),
  Location(
    id: 'paris-01',
    city: 'Paris',
    countryCode: 'FR',
    displayName: 'Paris 01',
    supportedProtocols: {VpnProtocol.wireGuard, VpnProtocol.openVpn},
  ),
];

class _ReasonFixture {
  _ReasonFixture() {
    controller = VpnAppController(
      api: api,
      sessionStore: store,
      preferences: preferences,
      tunnel: tunnel,
      apiAnswered: answered,
    );
  }
  final answered = ValueNotifier<bool>(false);
  final api = _ReasonApi();
  final store = _ReasonStore();
  final preferences = _ReasonPreferences();
  final tunnel = _ReasonTunnel();
  late final VpnAppController controller;
  Future<void> dispose() async {
    controller.dispose();
    await tunnel.events.close();
  }
}

class _ReasonApi implements VpnApiRepository {
  UserProfile profile = _profile;

  /// What the server answers to the connection itself.
  ApiFailure? connectionFailure;
  ApiFailure? catalogueFailure;
  Completer<void>? registration;
  int registrations = 0;
  @override
  Future<UserProfile> me(String token) async => profile;
  @override
  Future<List<Location>> locations() async {
    if (catalogueFailure case final ApiFailure failure) throw failure;
    return _locations;
  }

  @override
  Future<DeviceList> listDevices(String token) async =>
      const DeviceList(limit: 2, devices: []);
  @override
  Future<DeviceConfiguration> registerDevice({
    required String token,
    required String name,
    required String publicKey,
    required String locationId,
    bool requestIpv6 = false,
  }) async {
    registrations++;
    await registration?.future;
    if (connectionFailure case final ApiFailure failure) throw failure;
    return const DeviceConfiguration(
      deviceId: 'device-test',
      address: '10.10.0.2/32',
      dns: ['1.1.1.1'],
      serverPublicKey: 'fixture-server-key',
      endpoint: '198.51.100.10:51820',
      allowedIps: ['0.0.0.0/0'],
    );
  }

  @override
  Future<void> logout(String token) async {}
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _ReasonStore implements SecureSessionStore {
  AuthSession? session = AuthSession(
    accessToken: 'fixture-session',
    expiresAt: DateTime.utc(2099),
  );
  @override
  Future<AuthSession?> readSession() async => session;
  @override
  Future<void> writeSession(AuthSession value, {String? userId}) async =>
      session = value;
  @override
  Future<String?> readCurrentDeviceId({required String userId}) async => null;
  @override
  Future<void> writeCurrentDeviceId({
    required String userId,
    required String deviceId,
  }) async {}
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _ReasonPreferences implements AppPreferenceStore {
  @override
  Future<String?> readThemeMode() async => null;
  @override
  Future<String?> readLocale() async => 'fr';
  @override
  Future<void> writeLocale(String? value) async {}
  @override
  Future<String?> readSelectedProtocol() async => null;
  @override
  Future<String?> readSelectedLocation() async => null;
  @override
  Future<void> writeSelectedLocation(String? value) async {}
  @override
  Future<bool?> readVerificationNeeded({required String userId}) async => false;
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _ReasonTunnel
    implements VpnTunnelGateway, NetworkReachabilityProbe, UpdateNetworkProbe {
  final events = StreamController<VpnRuntimeState>.broadcast();
  VpnRuntimeState state = const VpnRuntimeState(phase: VpnRuntimePhase.idle);
  NetworkReachability reachability = NetworkReachability.unknown;
  bool networkCut = false;
  int cutsAsked = 0;
  Completer<void>? cutAsked;
  bool permission = true;

  /// Published by native code with its refusal.
  String refusal = 'vpn_permission_denied';
  Completer<void>? permissionAsked;
  int stops = 0;
  NativeVpnException? startFailure;

  void emit(VpnRuntimeState next) {
    state = next;
    events.add(next);
  }

  @override
  Stream<VpnRuntimeState> get states => events.stream;
  @override
  Future<VpnRuntimeState> getState() async => state;
  @override
  Future<NetworkReachability> networkReachability() async => reachability;
  @override
  Future<bool> networkCutByUpdate() async {
    cutsAsked++;
    await cutAsked?.future;
    return networkCut;
  }

  @override
  Future<bool> requestVpnPermission() async {
    final int stopped = stops;
    await permissionAsked?.future;
    // As native code: a stop withdraws the request, whose answer reaches nobody.
    if (stopped != stops) {
      throw const NativeVpnException('session_operation_cancelled');
    }
    if (!permission) {
      // A refused start with no previous tunnel carries no native location.
      emit(
        VpnRuntimeState.fromWire({'status': 'error', 'message_code': refusal}),
      );
    }
    return permission;
  }

  @override
  Future<String> getOrCreateWireGuardPublicKey({
    required String accountId,
  }) async => 'public-key';
  @override
  Future<void> connectWireGuard({
    required String accountId,
    required DeviceConfiguration configuration,
    required Location location,
  }) async {
    if (startFailure case final NativeVpnException failure) throw failure;
  }

  @override
  Future<void> disconnect() async {
    stops++;
    emit(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
