import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/core/api_client.dart'
    show ApiHttpRequest, ApiHttpResponse, ApiHttpTransport;
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/device_profile.dart';
import 'package:fuzevpn_android/core/diagnostics.dart';
import 'package:fuzevpn_android/core/dns_filter.dart';
import 'package:fuzevpn_android/core/excluded_apps.dart';
import 'package:fuzevpn_android/core/guest_accounts.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/core/play_billing.dart';
import 'package:fuzevpn_android/core/repositories.dart';
import 'package:fuzevpn_android/core/smart_dns.dart';
import 'package:fuzevpn_android/features/auth/auth_page.dart';
import 'package:fuzevpn_android/features/auth/google_auth_page.dart';
import 'package:fuzevpn_android/features/auth/guest_claim_page.dart';
import 'package:fuzevpn_android/features/billing/subscription_card.dart';
import 'package:fuzevpn_android/features/home/home_shell.dart';
import 'package:fuzevpn_android/google_auth_controller.dart';
import 'package:fuzevpn_android/l10n/app_copy.dart';
import 'package:fuzevpn_android/native_vpn_bridge.dart';
import 'package:fuzevpn_android/widgets/page_messages.dart';
import 'package:fuzevpn_android/widgets/television_remote.dart';

import '../support/television_reading.dart';

// What becomes of an action is read where the user acts, whatever the length
// of the page and wherever the button is: the message is on screen, and so is
// the button. Measured with the real fonts, the status and navigation bars.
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

  group('PageMessages', _componentTests);
  _remoteSignInTest();
  _remoteReconnectTest();
  _reconnectTwiceTests();
  _tickedRowTests();
  _remoteTallControlTest();
  _visitTest();
  _openingTests();
  _keyboardTests();

  for (final _Case failure in _cases) {
    for (final _Screen screen in _screens) {
      for (final double scale in const [1, 2]) {
        for (final String language in ['fr', 'de', ...failure.longest]) {
          _pageTest(
            '${failure.name}: $screen, text at ${(scale * 100).round()} %, '
            '$language',
            screen,
            scale,
            language,
            failure.prepare,
            (tester, h) async {
              final Finder control = await failure.open(tester, h);
              await _press(tester, control, screen, row: failure.row);
              await failure.after?.call(tester, h);
              final BuildContext context = tester.element(
                find.byType(Scaffold).last,
              );
              final report = _read(
                tester,
                [
                  for (final (String key, Map<String, Object?> arguments)
                      in failure.message(h))
                    context.copy(key, arguments: arguments),
                ],
                control,
                long: failure.long,
                longest: failure.longest.contains(language),
              );
              expect(report.readable, isTrue, reason: report.text);
              expect(report.control, isTrue, reason: report.text);
              if (screen.television) {
                expect(focusIsHidden(tester), isFalse);
                if (!failure.replacesForm) {
                  expect(focusIsIn(control), isTrue);
                }
              }
            },
          );
        }
      }
    }
  }
}

/// The whole of [button] is on screen, without a gesture.
void _inSight(WidgetTester tester, Finder button) {
  final Rect place = tester.getRect(button);
  final Rect zone = shownArea(tester, tester.element(button));
  expect(
    place.top >= zone.top - .5 && place.bottom <= zone.bottom + .5,
    isTrue,
    reason: 'bouton $place, zone $zone',
  );
}

/// Pushes [page] over the page in front.
Future<void> _show(WidgetTester tester, Widget page) async {
  unawaited(
    Navigator.of(
      tester.element(find.byType(Scaffold).first),
    ).push<void>(MaterialPageRoute<void>(builder: (_) => page)),
  );
  await tester.pumpAndSettle();
}

/// The reconnection takes the message and its button away: the list moves up
/// under the finger. A second press there chooses no app.
void _reconnectTwiceTests() {
  for (final _Screen screen in _screens.where((s) => !s.television)) {
    for (final String language in const ['fr', 'en']) {
      _pageTest(
        'the reconnection pressed twice at the same place chooses no app: '
        '$screen, $language',
        screen,
        1,
        language,
        _awaitedReconnection.prepare,
        (tester, h) async {
          final Finder app = await _awaitedReconnection.open(tester, h);
          await _reach(tester, app);
          await tester.tap(app);
          await tester.pumpAndSettle();
          final Set<String> chosen = Set.of(h.controller.excludedApps);
          expect(chosen, hasLength(1));

          final permission = h.tunnel.permission = Completer<void>();
          final Finder reconnect = find.byKey(
            const ValueKey('split-tunnel-reconnect'),
          );
          expect(reconnect.hitTestable(), findsOneWidget);
          final Offset finger = tester.getCenter(reconnect);
          await tester.tapAt(finger);
          await tester.pump();
          await tester.pump(const Duration(milliseconds: 150));
          expect(reconnect, findsNothing);
          await tester.tapAt(finger);
          await tester.pump();
          final Set<String> reconnected = Set.of(h.controller.excludedApps);

          permission.complete();
          for (var turn = 0; turn < 10; turn++) {
            await tester.pump(const Duration(seconds: 1));
          }
          expect(reconnected, chosen);
          // Once reconnected, the apps can be chosen again.
          await _reach(tester, app);
          await tester.tap(app);
          await tester.pump();
          expect(h.controller.excludedApps, isEmpty);
        },
      );
    }
  }
}

/// The remote goes through the page of a refused sign-in, enlarged, while the
/// message is there.
void _remoteSignInTest() {
  final _Screen television = _screens.last;
  final _Case refused = _refusedSignIn();
  _pageTest(
    'the remote corrects a refused sign-in under the message',
    television,
    2,
    'de',
    refused.prepare,
    (tester, h) async {
      final Finder submit = await refused.open(tester, h);
      await _press(tester, submit, television);
      expect(h.controller.notice?.kind, AppNoticeKind.error);

      final remote = RemoteReader(tester, [
        find
            .byWidgetPredicate(
              (Widget widget) =>
                  widget is Text &&
                  widget.data ==
                      tester
                          .element(find.byType(AuthenticationPage))
                          .copy(
                            h.controller.notice!.messageKey,
                            arguments: h.controller.notice!.arguments,
                          ),
            )
            .hitTestable(),
      ]);
      expect(remote.unread, isEmpty);
      for (final (String key, LogicalKeyboardKey arrow) in const [
        ('auth-login-password', LogicalKeyboardKey.arrowUp),
        ('auth-login-email', LogicalKeyboardKey.arrowUp),
        ('auth-login-submit', LogicalKeyboardKey.arrowDown),
      ]) {
        final Finder control = find.byKey(ValueKey(key));
        await remote.pressTo(control, arrow: arrow);
        final Rect shown = shownArea(tester, tester.element(control));
        final Rect place = tester.getRect(control);
        expect(
          math.min(shown.bottom, place.bottom) - math.max(shown.top, place.top),
          greaterThanOrEqualTo(place.height / 2),
          reason: '$key $place in $shown',
        );
      }
      expect(h.controller.notice?.kind, AppNoticeKind.error);
    },
  );
}

/// The remote goes from the app just ticked to the button that applies the
/// choice, and reads on its way what the reconnection exposes.
void _remoteReconnectTest() {
  for (final double scale in const [1, 1.5, 2]) {
    _pageTest(
      'the remote reaches the reconnection a ticked app waits for, text at '
          '${(scale * 100).round()} %',
      _screens.last,
      scale,
      'de',
      _awaitedReconnection.prepare,
      (tester, h) async {
        final Finder app = await _awaitedReconnection.open(tester, h);
        await _press(tester, app, _screens.last);
        final BuildContext context = tester.element(
          find.byType(SplitTunnelPage),
        );
        final remote = RemoteReader(tester, [
          for (final (String key, _) in _awaitedReconnection.message(h))
            find.text(context.copy(key)),
        ]);
        await remote.pressTo(
          find.byKey(const ValueKey('split-tunnel-reconnect')),
          arrow: LogicalKeyboardKey.arrowUp,
        );
        expect(focusIsHidden(tester), isFalse);
        expect(remote.unread, isEmpty);
      },
    );
  }
}

/// The introduction of the page goes away with the first choice while the
/// message arrives: what was pressed stays under the finger all the same.
void _tickedRowTests() {
  for (final _Screen screen in _screens.where((s) => !s.television)) {
    for (final double scale in const [1, 1.3]) {
      for (final String app in const ['01', '04', '08', '12']) {
        _pageTest(
          'split tunnel, app $app pressed twice at the same place: $screen, '
              'text at ${(scale * 100).round()} %',
          screen,
          scale,
          'fr',
          _connectedTo('city-07'),
          (tester, h) async {
            await _show(tester, SplitTunnelPage(controller: h.controller));
            final Finder row = find.byKey(
              ValueKey('split-tunnel-app-org.example.app$app'),
            );
            await _reach(tester, row);
            final Offset finger = tester
                .getRect(row)
                .intersect(shownArea(tester, tester.element(row)))
                .center;

            await tester.tapAt(finger);
            await tester.pumpAndSettle();
            expect(h.controller.excludedApps, {'org.example.app$app'});
            expect(row, findsOneWidget);
            // The first ones were where the message is: they go under it.
            final Rect shown = shownArea(tester, tester.element(row));
            expect(tester.getRect(row).intersect(shown), tester.getRect(row));

            await tester.tapAt(finger);
            await tester.pumpAndSettle();
            expect(
              h.controller.excludedApps,
              shown.contains(finger) ? isEmpty : {'org.example.app$app'},
            );
          },
        );
      }
    }
  }
}

/// A message leaves less of the page: a setting taller than that is reached all
/// the same, from above and from below.
void _remoteTallControlTest() {
  final _Screen television = _screens.last;
  _pageTest(
    'the remote reaches a setting taller than what a message leaves',
    television,
    2,
    'fr',
    (h) => h.api.revocationFailure = _unavailable,
    (tester, h) async {
      await _openAccount(tester);
      await h.controller.revokeDevice(h.api.devices.last);
      await tester.pumpAndSettle();
      final Finder setting = find.byKey(const ValueKey('smart-dns-open'));
      final remote = RemoteReader(tester, const <Finder>[]);
      await remote.pressTo(setting);
      expect(
        tester.getSize(setting).height,
        greaterThan(shownArea(tester, tester.element(setting)).height),
      );
      await remote.pressTo(find.byKey(const ValueKey('account-legal')));
      await remote.pressTo(setting, arrow: LogicalKeyboardKey.arrowUp);
      expect(focusIsHidden(tester), isFalse);
    },
  );
}

/// A visit of the account and a return to the app read the subscription, which
/// nobody asked for: what they find stays in the card.
void _visitTest() {
  _pageTest(
    'account, only what was asked for is told above the page',
    _screens.first,
    1,
    'fr',
    (h) => h.billing.failure = _unavailable,
    (tester, h) async {
      final Finder told = find.descendant(
        of: find.byKey(const ValueKey('page-messages')),
        matching: find.byType(BillingMessage),
      );
      final Finder inCard = find.descendant(
        of: find.byKey(const ValueKey('account-subscription')),
        matching: find.byType(BillingMessage, skipOffstage: false),
      );
      final Finder refresh = find.byKey(const ValueKey('subscription-refresh'));
      await _openAccount(tester);
      await _reach(tester, refresh);
      expect(h.controller.billing.messageKey, 'billing.readError');
      expect(told, findsNothing);
      expect(inCard, findsOneWidget);

      final Rect button = tester.getRect(refresh);
      await tester.tap(refresh);
      await tester.pumpAndSettle();
      expect(told, findsOneWidget);
      expect(inCard, findsNothing);
      expect(tester.getRect(refresh), button);

      await tester.tap(find.byIcon(Icons.shield_outlined).first);
      await tester.pumpAndSettle();
      await _openAccount(tester);
      expect(h.controller.billing.messageKey, 'billing.readError');
      expect(told, findsNothing);
      expect(inCard, findsOneWidget);

      // Coming back to the app reads the purchases of the phone too.
      h.billing.failure = null;
      h.play.owned = const [_foreignPurchase];
      await h.controller.billing.onAppResumed();
      await tester.pumpAndSettle();
      expect(h.controller.billing.messageKey, 'billing.playReceiptUnlinked');
      expect(told, findsNothing);
      expect(inCard, findsOneWidget);
    },
  );
}

/// The page of an account that cannot be reached opens with its message: what
/// connects, or disconnects, is there without a gesture.
void _openingTests() {
  final Finder connect = find.byKey(const ValueKey('restoration-connect-vpn'));
  for (final running in const [false, true]) {
    for (final _Screen screen in _screens) {
      for (final double scale in const [1, 2]) {
        for (final String language in const ['fr', 'de']) {
          _pageTest(
            'opened without a network${running ? ', a VPN running' : ''}: '
            '$screen, text at ${(scale * 100).round()} %, $language',
            screen,
            scale,
            language,
            (h) {
              _offline(h);
              if (running) {
                h.tunnel.state = VpnRuntimeState(
                  phase: VpnRuntimePhase.connected,
                  protocol: VpnProtocol.wireGuard,
                  locationId: 'city-07',
                  connectedAt: DateTime.now(),
                );
              }
            },
            (tester, h) async {
              expect(h.controller.notice, isNotNull);
              _inSight(
                tester,
                running
                    ? find.byKey(const ValueKey('restoration-disconnect-vpn'))
                    : connect,
              );
            },
          );
        }
      }
    }
  }

  for (final _Screen screen in _screens) {
    testWidgets('a silent request that gives up leaves the button in place: '
        '$screen', (tester) async {
      tester.view.devicePixelRatio = 1;
      tester.view.physicalSize = Size(screen.width, screen.height);
      tester.view.padding = FakeViewPadding(
        top: screen.top,
        bottom: screen.bottom,
      );
      addTearDown(tester.view.reset);
      final h = _PageFixture();
      _offline(h);
      h.api.silence = const Duration(seconds: 20);
      unawaited(h.controller.initialize());
      await tester.pumpWidget(
        FuzeVpnApp(
          controller: h.controller,
          autoInitialize: false,
          device: DeviceProfile(television: screen.television),
        ),
      );
      Future<void> seconds(int count) async {
        for (var second = 0; second < count; second++) {
          await tester.pump(const Duration(seconds: 1));
        }
      }

      await seconds(8);
      _inSight(tester, connect);
      final double before = tester.getTopLeft(connect).dy;
      expect(h.controller.notice, isNull);
      await seconds(16);
      expect(h.controller.notice, isNotNull);
      _inSight(tester, connect);
      // On a taller screen, the page was centred and ends sooner.
      expect(
        tester.getTopLeft(connect).dy,
        closeTo(before, screen.height == 800 ? 48 : 8),
      );
      await tester.pumpWidget(const SizedBox.shrink());
      await h.dispose();
    });
  }
}

/// A refused sign-in is corrected with the keyboard open: what is typed stays
/// whole, and the message is there again once it closes.
void _keyboardTests() {
  void open(WidgetTester tester, _Screen screen, double keyboard) {
    final double ratio = tester.view.devicePixelRatio;
    tester.view.viewInsets = FakeViewPadding(bottom: keyboard * ratio);
    tester.view.padding = FakeViewPadding(
      top: screen.top * ratio,
      bottom: keyboard > 0 ? 0 : screen.bottom * ratio,
    );
  }

  _pageTest(
    'an app searched for, then ticked over the keyboard: the button that '
        'applies the choice is there',
    _screens.first,
    1,
    'fr',
    _awaitedReconnection.prepare,
    (tester, h) async {
      final Finder app = await _awaitedReconnection.open(tester, h);
      final Finder search = find.byKey(const ValueKey('split-tunnel-search'));
      await _reach(tester, search);
      await tester.tap(search);
      open(tester, _screens.first, 280);
      await tester.pumpAndSettle();
      await tester.enterText(search, 'application 12');
      await tester.pumpAndSettle();
      await _reach(tester, app);
      await tester.tap(app);
      await tester.pumpAndSettle();
      expect(focusIsIn(search), isTrue);
      final Finder reconnect = find.byKey(
        const ValueKey('split-tunnel-reconnect'),
      );
      _inSight(tester, reconnect);
      _inSight(tester, app);
      expect(reconnect.hitTestable(), findsOneWidget);
    },
  );

  for (final (_Screen screen, double keyboard) in const [
    (_Screen('360x640', 360, 640), 280.0),
    (_Screen('640x360', 640, 360), 190.0),
  ]) {
    for (final double scale in const [1, 1.3, 2]) {
      for (final bool google in const [false, true]) {
        _pageTest(
          'the keyboard leaves room for what is typed after a refusal: '
              '${google ? 'Google' : 'e-mail'}, $screen, '
              'text at ${(scale * 100).round()} %',
          screen,
          scale,
          'fr',
          _refusedSignIn().prepare,
          (tester, h) async {
            final Finder field = find.byKey(
              ValueKey(google ? 'google-fuze-password' : 'auth-login-password'),
            );
            final _Case refused = google
                ? _refusedGoogle
                : _refusedSignIn(loginOnly: true);
            await _press(tester, await refused.open(tester, h), screen);
            // The page behind has its own.
            final Finder message = find
                .byKey(const ValueKey('page-messages'))
                .last;
            expect(tester.getSize(message).height, greaterThan(50));

            await _reach(tester, field);
            await tester.tap(field);
            open(tester, screen, keyboard);
            await tester.pumpAndSettle();
            await tester.enterText(field, 'fixture passwor');
            await tester.pumpAndSettle();
            expect(focusIsIn(field), isTrue);
            final RenderBox typed = tester
                .state<EditableTextState>(
                  find.descendant(
                    of: field,
                    matching: find.byType(EditableText),
                  ),
                )
                .renderEditable;
            final Rect line = typed.localToGlobal(Offset.zero) & typed.size;
            final Rect zone = shownArea(tester, tester.element(field));
            // Enlarged twice, a line and the margins its caret keeps are more
            // than a low screen has: a part of that margin is cut.
            expect(
              line.intersect(zone).height,
              greaterThanOrEqualTo(line.height - (scale == 2 ? 10 : .5)),
              reason: 'ligne tapée $line, zone $zone',
            );

            open(tester, screen, 0);
            await tester.pumpAndSettle();
            expect(tester.getSize(message).height, greaterThan(50));
          },
        );
      }
    }
  }
}

/// A page of forty rows, whose messages change as the test asks.
void _componentTests() {
  Future<ValueNotifier<List<String>>> open(
    WidgetTester tester, {
    bool television = false,
    double rowHeight = 60,
    double height = 640,
    bool action = false,
  }) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = Size(360, height);
    addTearDown(tester.view.reset);
    final told = ValueNotifier<List<String>>(const []);
    addTearDown(told.dispose);
    final Widget page = Scaffold(
      body: ValueListenableBuilder<List<String>>(
        valueListenable: told,
        builder: (context, messages, _) => PageMessages(
          others: [
            // As the notices, which all close at the top.
            if (messages.isNotEmpty)
              IconButton(
                key: const ValueKey('close'),
                tooltip: 'Close',
                onPressed: () => told.value = const [],
                icon: const Icon(Icons.close),
              ),
            for (final String text in messages)
              Semantics(
                key: ValueKey(text),
                liveRegion: true,
                child: Text(text),
              ),
          ],
          reminders: [if (action) const Text('To be done')],
          action: action
              ? TextButton(
                  key: const ValueKey('action'),
                  onPressed: () {},
                  child: const Text('Do it'),
                )
              : null,
          child: ListView(
            key: const ValueKey('page'),
            children: [
              const SizedBox(height: 60, child: TextField()),
              for (var row = 1; row < 40; row++)
                SizedBox(
                  height: rowHeight,
                  child: TextButton(
                    key: ValueKey(row),
                    onPressed: () {},
                    child: Text('Row $row'),
                  ),
                ),
            ],
          ),
        ),
      ),
    );
    await tester.pumpWidget(
      MaterialApp(
        home: page,
        builder: (context, child) =>
            television ? TelevisionRemote(child: child!) : child!,
      ),
    );
    await tester.pumpAndSettle();
    return told;
  }

  double topOf(WidgetTester tester, int row) =>
      tester.getTopLeft(find.byKey(ValueKey(row))).dy;

  ScrollPosition page(WidgetTester tester) => tester
      .state<ScrollableState>(
        find
            .descendant(
              of: find.byKey(const ValueKey('page')),
              matching: find.byType(Scrollable),
            )
            .first,
      )
      .position;

  testWidgets('a message leaves what the page shows in place, and its close '
      'too', (tester) async {
    final told = await open(tester);
    page(tester).jumpTo(300);
    await tester.pump();
    final double row = topOf(tester, 12);
    await tester.tap(find.byKey(const ValueKey(12)));
    told.value = const ['A message'];
    await tester.pumpAndSettle();
    expect(find.text('A message'), findsOneWidget);
    expect(topOf(tester, 12), row);
    told.value = const ['A message\non two lines', 'and another'];
    await tester.pumpAndSettle();
    expect(topOf(tester, 12), row);
    told.value = const [];
    await tester.pumpAndSettle();
    expect(topOf(tester, 12), row);
    expect(page(tester).pixels, 300);
  });

  testWidgets('a page at its beginning, where nothing was done, starts '
      'lower', (tester) async {
    final told = await open(tester);
    told.value = const ['A message'];
    await tester.pumpAndSettle();
    expect(page(tester).pixels, 0);
    expect(
      tester.getTopLeft(find.byType(TextField)).dy,
      greaterThanOrEqualTo(tester.getBottomLeft(find.text('A message')).dy),
    );
    told.value = const [];
    await tester.pumpAndSettle();
    expect(page(tester).pixels, 0);
    expect(tester.getTopLeft(find.byType(TextField)).dy, 0);
  });

  testWidgets('what was touched near the top stays under the message', (
    tester,
  ) async {
    final told = await open(tester);
    page(tester).jumpTo(300);
    await tester.pump();
    await tester.tap(find.byKey(const ValueKey(6)));
    told.value = [for (var line = 0; line < 8; line++) 'Line $line'];
    await tester.pumpAndSettle();
    final Rect zone = shownArea(
      tester,
      tester.element(find.byKey(const ValueKey(6))),
    );
    expect(topOf(tester, 6), greaterThanOrEqualTo(zone.top));
  });

  testWidgets('a field that keeps the focus, scrolled away, changes nothing', (
    tester,
  ) async {
    final told = await open(tester);
    await tester.tap(find.byType(TextField));
    await tester.pumpAndSettle();
    page(tester).jumpTo(1000);
    await tester.pump();
    final double row = topOf(tester, 22);
    await tester.tap(find.byKey(const ValueKey(22)));
    told.value = const ['A message'];
    await tester.pumpAndSettle();
    expect(topOf(tester, 22), row);
  });

  testWidgets('a field being filled in stays in sight', (tester) async {
    final told = await open(tester);
    await tester.tap(find.byType(TextField));
    await tester.pumpAndSettle();
    final focused = FocusManager.instance.primaryFocus;
    told.value = [for (var line = 0; line < 8; line++) 'Line $line'];
    await tester.pumpAndSettle();
    expect(FocusManager.instance.primaryFocus, same(focused));
    expect(focusIsHidden(tester), isFalse);
    expect(page(tester).pixels, lessThan(12));
  });

  testWidgets('messages longer than half the page scroll in their own area', (
    tester,
  ) async {
    final told = await open(tester);
    told.value = [for (var line = 0; line < 60; line++) 'Line $line'];
    await tester.pumpAndSettle();
    final Finder area = find.byKey(const ValueKey('page-messages'));
    expect(tester.getSize(area).height, 640 * PageMessages.share);
    expect(find.text('Line 0').hitTestable(), findsOneWidget);
    expect(find.text('Line 59').hitTestable(), findsNothing);
    await tester.scrollUntilVisible(
      find.text('Line 59').hitTestable(),
      200,
      scrollable: find.descendant(of: area, matching: find.byType(Scrollable)),
    );
    expect(page(tester).pixels, 0);
    told.value = [for (var line = 0; line < 61; line++) 'Other line $line'];
    await tester.pumpAndSettle();
    expect(find.text('Other line 0').hitTestable(), findsOneWidget);
  });

  testWidgets('what is to be done stays in sight under longer messages', (
    tester,
  ) async {
    final told = await open(tester, action: true);
    final Finder area = find.byKey(const ValueKey('page-messages'));
    final Finder action = find.byKey(const ValueKey('action'));
    final double gap =
        tester.getTopLeft(action).dy - tester.getBottomLeft(area).dy;
    told.value = [for (var line = 0; line < 60; line++) 'Line $line'];
    await tester.pumpAndSettle();
    expect(find.text('Line 0').hitTestable(), findsOneWidget);
    expect(find.text('To be done').hitTestable(), findsNothing);
    expect(action.hitTestable(), findsOneWidget);
    expect(tester.getTopLeft(action).dy - tester.getBottomLeft(area).dy, gap);
    expect(
      tester.getTopLeft(find.byKey(const ValueKey('page'))).dy,
      640 * PageMessages.shareWithAction,
    );
  });

  testWidgets('a low page keeps its half, and what is to be done comes after '
      'the messages', (tester) async {
    final told = await open(tester, action: true, height: 220);
    told.value = [for (var line = 0; line < 60; line++) 'Line $line'];
    await tester.pumpAndSettle();
    final Finder area = find.byKey(const ValueKey('page-messages'));
    expect(tester.getSize(area).height, 220 * PageMessages.share);
    final Finder action = find.byKey(const ValueKey('action'));
    expect(action.hitTestable(), findsNothing);
    await tester.scrollUntilVisible(
      action.hitTestable(),
      200,
      scrollable: find.descendant(of: area, matching: find.byType(Scrollable)),
    );
  });

  testWidgets('a message that comes under older ones is the one shown', (
    tester,
  ) async {
    final told = await open(tester);
    final List<String> older = [for (var line = 0; line < 30; line++) '$line'];
    told.value = older;
    await tester.pumpAndSettle();
    told.value = [...older, 'The last one'];
    await tester.pumpAndSettle();
    expect(find.text('The last one').hitTestable(), findsOneWidget);
    told.value = ['The first one', ...told.value];
    await tester.pumpAndSettle();
    expect(find.text('The first one').hitTestable(), findsOneWidget);
    expect(page(tester).pixels, 0);
  });

  testWidgets('the remote keeps the button it pressed, and reads the whole '
      'message', (tester) async {
    final told = await open(tester, television: true);
    final remote = RemoteReader(tester, const []);
    final Finder close = find.byKey(const ValueKey('close'));
    await remote.pressTo(find.byKey(const ValueKey(20)));
    final double row = topOf(tester, 20);
    told.value = [for (var line = 0; line < 30; line++) 'Line $line'];
    await tester.pumpAndSettle();
    expect(focusIsIn(find.byKey(const ValueKey(20))), isTrue);
    expect(focusIsHidden(tester), isFalse);
    expect(topOf(tester, 20), row);

    final reader = RemoteReader(tester, [
      for (var line = 0; line < 30; line++) find.text('Line $line'),
    ]);
    await reader.pressTo(close, arrow: LogicalKeyboardKey.arrowUp);
    await reader.pressTo(find.byType(TextField));
    expect(reader.unread, isEmpty);
    await reader.pressTo(close, arrow: LogicalKeyboardKey.arrowUp);
    await tester.sendKeyEvent(LogicalKeyboardKey.select);
    await tester.pumpAndSettle();
    expect(told.value, isEmpty);
    expect(focusIsHidden(tester), isFalse);
  });

  testWidgets('the button OK was pressed on stays in sight, even when the '
      'action drops the focus', (tester) async {
    final told = await open(tester, television: true);
    final remote = RemoteReader(tester, const []);
    await remote.pressTo(find.byKey(const ValueKey(20)));
    await remote.press(LogicalKeyboardKey.arrowUp);
    await remote.press(LogicalKeyboardKey.arrowUp);
    page(tester).jumpTo(topOf(tester, 18) + page(tester).pixels - 100);
    await tester.pumpAndSettle();
    expect(focusIsIn(find.byKey(const ValueKey(18))), isTrue);
    await tester.sendKeyEvent(LogicalKeyboardKey.select);
    FocusManager.instance.primaryFocus!.unfocus();
    told.value = [for (var line = 0; line < 30; line++) 'Line $line'];
    await tester.pumpAndSettle();
    final Finder button = find.byKey(const ValueKey(18));
    expect(
      tester.getTopLeft(button).dy,
      greaterThanOrEqualTo(shownArea(tester, tester.element(button)).top),
    );
  });

  testWidgets('a screen reader meets the message before the page, once', (
    tester,
  ) async {
    final semantics = tester.ensureSemantics();
    final told = await open(tester);
    told.value = const ['A message'];
    await tester.pumpAndSettle();
    final List<String> read = [
      for (final node in tester.semantics.simulatedAccessibilityTraversal())
        node.label,
    ];
    expect(read.indexOf('A message'), lessThan(read.indexOf('Row 1')));
    expect(read.where((label) => label == 'A message'), hasLength(1));
    expect(
      tester.getSemantics(find.text('A message')),
      isSemantics(label: 'A message', isLiveRegion: true),
    );
    semantics.dispose();
  });
}

/// Presses [control] as the user of [screen] does, near the bottom of the
/// page when it has to be scrolled to. The remote goes down to [row], then to
/// the control on one side or the other.
Future<void> _press(
  WidgetTester tester,
  Finder control,
  _Screen screen, {
  Finder? row,
}) async {
  if (screen.television) {
    final remote = RemoteReader(tester, const <Finder>[]);
    await remote.pressTo(row ?? control, limit: 120);
    if (row != null) {
      for (final LogicalKeyboardKey arrow in const [
        LogicalKeyboardKey.arrowRight,
        LogicalKeyboardKey.arrowLeft,
      ]) {
        if (!focusIsIn(control)) await remote.press(arrow);
      }
    }
    expect(focusIsIn(control), isTrue);
    await tester.sendKeyEvent(LogicalKeyboardKey.select);
  } else {
    await _reach(tester, control);
    await tester.tap(control);
  }
  await tester.pump();
  await tester.pumpAndSettle();
  // Storage and the service are asked three times before a refusal is told.
  await tester.pump(const Duration(seconds: 2));
  await tester.pumpAndSettle();
}

/// Scrolls the page in front just enough to show [target] whole.
Future<void> _reach(WidgetTester tester, Finder target) async {
  final Finder dialog = find.byType(Dialog);
  final ScrollableState? page = tester
      .stateList<ScrollableState>(
        find.descendant(
          of: dialog.evaluate().isEmpty ? find.byType(Scaffold).last : dialog,
          matching: find.byType(Scrollable),
        ),
      )
      .where(
        (ScrollableState area) =>
            Visibility.of(area.context) &&
            area.axisDirection == AxisDirection.down &&
            area.position.maxScrollExtent > 0 &&
            area.context.findAncestorStateOfType<EditableTextState>() == null,
      )
      .firstOrNull;
  // Everything is on screen.
  if (page == null) return;
  for (var turn = 0; turn < 60 && target.evaluate().isEmpty; turn++) {
    page.position.jumpTo(page.position.pixels + 100);
    await tester.pump();
  }
  await Scrollable.ensureVisible(
    tester.element(target),
    alignmentPolicy: ScrollPositionAlignmentPolicy.keepVisibleAtEnd,
  );
  await tester.pumpAndSettle();
}

/// Where the lines of [texts] and the [control] are in what the screen shows.
/// Read: every line of the first text and the beginning of the next one are on
/// screen, and all of them when the text is not enlarged, except in the
/// [longest] languages. Of a [long] text, enlarged, the first lines: the rest
/// scrolls.
({bool readable, bool control, String text}) _read(
  WidgetTester tester,
  List<String> texts,
  Finder control, {
  required bool long,
  bool longest = false,
}) {
  final double scale = tester.platformDispatcher.textScaleFactor;
  final List<String> places = [];
  bool readable = true;
  for (final (int index, String text) in texts.indexed) {
    final Finder found = find.text(text, skipOffstage: false);
    // A page behind may still hold the same message.
    final Element? element = found
        .evaluate()
        .where((Element text) => Visibility.of(text))
        .lastOrNull;
    if (element == null) {
      places.add('"$text" absent');
      readable = false;
      continue;
    }
    final Rect zone = shownArea(tester, element);
    final List<Rect> lines = _linesOf(tester, element);
    final int shown = lines
        .where(
          (Rect line) =>
              line.top >= zone.top - .5 && line.bottom <= zone.bottom + .5,
        )
        .length;
    places.add(
      '${lines.first.top.round()}..${lines.last.bottom.round()} '
      '($shown/${lines.length} lignes, zone ${zone.top.round()}..'
      '${zone.bottom.round()})',
    );
    final int needed = scale == 1 && !longest
        ? lines.length
        : scale > 1 && long
        ? math.min(const [4, 0][index], lines.length)
        : index == 0
        ? lines.length
        : 1;
    if (shown < needed) readable = false;
  }
  if (control.evaluate().isEmpty) {
    // Pushed so far down that the page no longer builds it.
    return (
      readable: readable,
      control: false,
      text: 'message ${places.join(', ')} ; bouton absent',
    );
  }
  final Rect button = tester.getRect(control);
  final Rect zone = shownArea(tester, tester.element(control));
  return (
    readable: readable,
    control: button.height > zone.height
        // Enlarged, taller than what is left: where it was pressed.
        ? zone.contains(button.center)
        // The state of the VPN, above a button, may take a line more once it
        // failed: enlarged, that moves the button by that line.
        : button.top >= zone.top - .5 &&
              (scale == 1
                      ? button.bottom
                      : button.center.dy - button.height / 4) <=
                  zone.bottom + .5,
    text:
        'message ${places.join(', ')} ; bouton ${button.top.round()}..'
        '${button.bottom.round()}, zone ${zone.top.round()}..'
        '${zone.bottom.round()}',
  );
}

List<Rect> _linesOf(WidgetTester tester, Element element) {
  final RenderParagraph paragraph = tester.renderObject<RenderParagraph>(
    find.descendant(
      of: find.byElementPredicate(
        (Element other) => other == element,
        skipOffstage: false,
      ),
      matching: find.byType(RichText, skipOffstage: false),
      matchRoot: true,
      skipOffstage: false,
    ),
  );
  final Matrix4 toScreen = paragraph.getTransformTo(null);
  final List<Rect> lines = <Rect>[];
  for (final TextBox box in paragraph.getBoxesForSelection(
    TextSelection(
      baseOffset: 0,
      extentOffset: paragraph.text.toPlainText().length,
    ),
  )) {
    final Rect rect = MatrixUtils.transformRect(toScreen, box.toRect());
    if (lines.isNotEmpty && (lines.last.center.dy - rect.center.dy).abs() < 4) {
      lines.last = lines.last.expandToInclude(rect);
    } else {
      lines.add(rect);
    }
  }
  return lines;
}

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
  _Screen('360x800', 360, 800),
  _Screen('TV 960x540', 960, 540, top: 0, bottom: 0, television: true),
];

typedef _Text = (String, Map<String, Object?>);

/// An action of a page that fails, and what then has to be read.
class _Case {
  const _Case(
    this.name, {
    required this.open,
    required this.message,
    this.prepare,
    this.row,
    this.after,
    this.replacesForm = false,
    this.long = false,
    this.longest = const <String>[],
  });
  final String name;
  final void Function(_PageFixture h)? prepare;

  /// Opens the page, and says what the user presses there.
  final Future<Finder> Function(WidgetTester tester, _PageFixture h) open;

  /// The row of that control, for a remote.
  final Finder? row;
  final Future<void> Function(WidgetTester tester, _PageFixture h)? after;

  /// The progress takes the place of the form: its button is a new one, that
  /// the remote goes back to.
  final bool replacesForm;

  /// The message, enlarged, takes more than the room it may have.
  final bool long;

  /// Where the message takes the most room, besides the usual languages.
  final List<String> longest;
  final List<_Text> Function(_PageFixture h) message;
}

List<_Text> _notice(_PageFixture h) => [
  (h.controller.notice!.titleKey, h.controller.notice!.arguments),
  (h.controller.notice!.messageKey, h.controller.notice!.arguments),
];

const _unavailable = ApiException(
  statusCode: 503,
  errorCode: 'service_unavailable',
);

void _offline(_PageFixture h) {
  h.api.accountFailure = const ApiNetworkException(stage: 'dns');
  h.tunnel.target = const PreparedTarget(
    accountId: 'page-user',
    deviceId: 'device-1',
    locationId: 'city-07',
    locationName: 'Ville 07',
  );
}

final _refusedGoogle = _Case(
  'Google sign-in, the password of the account to link refused',
  prepare: (h) => h.store.session = null,
  open: (tester, h) async {
    await _show(
      tester,
      GoogleAuthenticationPage(
        controller: h.controller,
        purpose: GoogleAuthPurpose.authenticate,
      ),
    );
    final Finder password = find.byKey(const ValueKey('google-fuze-password'));
    await _reach(tester, password);
    tester.widget<TextFormField>(password).controller!.text = 'fixture';
    return find.byKey(const ValueKey('google-password-confirm'));
  },
  replacesForm: true,
  message: (_) => const [('google.invalidPassword', {})],
);

/// Fills in fields as a password manager does, without the keyboard.
Future<void> _fill(WidgetTester tester, Map<String, String> fields) async {
  for (final MapEntry(:String key, value: String text) in fields.entries) {
    final Finder field = find.byKey(ValueKey(key));
    await _reach(tester, field);
    tester.widget<TextFormField>(field).controller!.text = text;
  }
}

/// [loginOnly] has a bar above the form.
_Case _refusedSignIn({bool loginOnly = false}) => _Case(
  'sign-in refused',
  prepare: (h) => h
    ..store.session = null
    ..api.loginFailure = const ApiException(
      statusCode: 401,
      errorCode: 'invalid_credentials',
    ),
  open: (tester, h) async {
    await _show(
      tester,
      loginOnly
          ? AuthenticationPage(controller: h.controller)
          : AuthenticationPage.withRegistration(controller: h.controller),
    );
    await _fill(tester, _credentials);
    return find.byKey(const ValueKey('auth-login-submit'));
  },
  message: _notice,
);

const _credentials = {
  'auth-login-email': 'user@example.test',
  'auth-login-password': 'fixture password',
};

void Function(_PageFixture h) _connectedTo(String locationId) =>
    (h) => h.tunnel.state = VpnRuntimeState(
      phase: VpnRuntimePhase.connected,
      protocol: VpnProtocol.wireGuard,
      locationId: locationId,
      connectedAt: DateTime.now(),
      excludedApps: const [],
    );

/// An app ticked while a VPN runs, which keeps the list of its start.
final _awaitedReconnection = _Case(
  'split tunnel, a choice the VPN in use does not have',
  prepare: _connectedTo('city-07'),
  open: (tester, h) async {
    await _show(tester, SplitTunnelPage(controller: h.controller));
    return find.byKey(const ValueKey('split-tunnel-app-org.example.app12'));
  },
  after: (tester, _) async {
    final Finder reconnect = find.byKey(
      const ValueKey('split-tunnel-reconnect'),
    );
    if (!DeviceProfile.of(tester.element(reconnect)).television) {
      _inSight(tester, reconnect);
    } else if (tester.platformDispatcher.textScaleFactor > 1) {
      // A remote reads the message on its way to the button, at its end.
      return;
    }
    expect(reconnect.hitTestable(), findsOneWidget);
  },
  message: (_) => const [
    ('splitTunnel.reconnectMessage', {}),
    ('splitTunnel.reconnectExposure', {}),
  ],
  long: true,
  longest: const ['ru', 'mg', 'ml'],
);

/// The button that removes the last device of the account page.
Future<Finder> _removal(WidgetTester tester) async {
  await _reach(tester, _deviceList);
  await tester.tap(_deviceList);
  await tester.pumpAndSettle();
  final BuildContext context = tester.element(find.byType(AccountPage));
  return find
      .ancestor(
        of: find.text(context.copy('action.remove')),
        matching: find.bySubtype<TextButton>(),
      )
      .last;
}

Future<void> _confirmRemoval(WidgetTester tester, _PageFixture _) async {
  final BuildContext context = tester.element(find.byType(AccountPage));
  await tester.tap(
    find.widgetWithText(FilledButton, context.copy('action.remove')),
  );
  await tester.pumpAndSettle();
}

Future<void> _openAccount(WidgetTester tester) async {
  await tester.tap(find.byIcon(Icons.person_outline));
  await tester.pumpAndSettle();
}

/// The button [key] of the subscription card.
Future<Finder> _subscriptionAction(WidgetTester tester, String key) async {
  await _openAccount(tester);
  if (DeviceProfile.of(tester.element(find.byType(AccountPage))).television) {
    // The remote enters the page below that card, then comes from above it.
    final remote = RemoteReader(tester, const <Finder>[]);
    await remote.pressTo(_deviceList);
    await remote.pressTo(
      find.byKey(const ValueKey('account-sign-out')),
      arrow: LogicalKeyboardKey.arrowUp,
    );
  }
  return find.byKey(ValueKey(key));
}

final Finder _deviceList = find.byKey(
  const PageStorageKey('account-devices-expansion'),
);

/// The actions side by side at the end of that card.
final Finder _subscriptionRow = find.ancestor(
  of: find.byKey(const ValueKey('subscription-refresh')),
  matching: find.byType(Wrap),
);

List<_Text> _billing(_PageFixture h) => [
  (h.controller.billing.messageKey!, const {}),
];

const _foreignPurchase = PlayPurchase(
  productId: 'premium',
  purchaseToken: 'fixture-purchase',
  state: 'purchased',
  obfuscatedAccountId: 'another-owner',
  acknowledged: true,
);

final _cases = <_Case>[
  _Case(
    'Premium, a restoration that finds nothing',
    open: (tester, h) async {
      await _show(tester, SubscriptionPaywallPage(controller: h.controller));
      return find.byKey(const ValueKey('subscription-selection-restore'));
    },
    message: (h) => [(h.controller.billing.messageKey!, const {})],
  ),
  _refusedGoogle,
  _Case(
    'account, a restoration that finds nothing',
    open: (tester, _) => _subscriptionAction(tester, 'subscription-restore'),
    row: _subscriptionRow,
    message: _billing,
  ),
  _Case(
    'account, a subscription that cannot be read',
    open: (tester, h) async {
      final Finder refresh = await _subscriptionAction(
        tester,
        'subscription-refresh',
      );
      h.billing.failure = _unavailable;
      return refresh;
    },
    row: _subscriptionRow,
    message: _billing,
    long: true,
  ),
  _Case(
    'account, a restoration that finds the purchase of another account',
    prepare: (h) => h.play.owned = const [_foreignPurchase],
    open: (tester, _) => _subscriptionAction(tester, 'subscription-restore'),
    row: _subscriptionRow,
    after: (tester, _) async => expect(
      find.byKey(
        const ValueKey('subscription-play-block'),
        skipOffstage: false,
      ),
      findsNothing,
      reason: 'said once',
    ),
    message: _billing,
    long: true,
  ),
  // The card gives that reason by itself, until an action tells it again.
  _Case(
    'account, a restoration that finds that purchase again',
    prepare: (h) => h.play.owned = const [_foreignPurchase],
    open: (tester, h) async {
      final Finder restore = await _subscriptionAction(
        tester,
        'subscription-restore',
      );
      await h.controller.billing.restorePurchases();
      await h.controller.billing.refreshSubscription();
      await tester.pumpAndSettle();
      expect(h.controller.billing.messageKey, isNull);
      await _reach(tester, restore);
      expect(
        find.byKey(
          const ValueKey('subscription-play-block'),
          skipOffstage: false,
        ),
        findsOneWidget,
      );
      return restore;
    },
    row: _subscriptionRow,
    message: _billing,
    long: true,
  ),
  _Case(
    'welcome, a restoration that finds nothing',
    prepare: (h) => h.store.session = null,
    open: (_, _) async => find.byKey(const ValueKey('welcome-restore')),
    message: (h) => [(h.controller.guestMessageKey!, const {})],
  ),
  _Case(
    'account restoration, a silent server',
    prepare: (h) {
      _offline(h);
      h.tunnel.startFailure = 'wireguard_handshake_timeout';
    },
    open: (tester, h) async =>
        find.byKey(const ValueKey('restoration-connect-vpn')),
    message: _notice,
  ),
  _Case(
    'account restoration, the VPN of another app',
    prepare: (h) {
      _offline(h);
      h.tunnel.refusal = 'vpn_permission_other_vpn';
    },
    open: (tester, h) async =>
        find.byKey(const ValueKey('restoration-connect-vpn')),
    message: _notice,
  ),
  _Case(
    'account, a device that cannot be removed',
    prepare: (h) => h.api.revocationFailure = _unavailable,
    open: (tester, h) async {
      await _openAccount(tester);
      return _removal(tester);
    },
    after: _confirmRemoval,
    message: _notice,
  ),
  // What an action before it told is still there: the last one is read.
  _Case(
    'account, a device that cannot be removed after a restoration',
    prepare: (h) => h.api.revocationFailure = _unavailable,
    open: (tester, h) async {
      await _openAccount(tester);
      final Finder restore = find.byKey(const ValueKey('subscription-restore'));
      await _reach(tester, restore);
      await tester.tap(restore);
      await tester.pumpAndSettle();
      expect(h.controller.billing.messageKey, 'billing.restoreEmpty');
      return _removal(tester);
    },
    after: _confirmRemoval,
    message: _notice,
  ),
  _Case(
    'account, a restoration after a device that cannot be removed',
    prepare: (h) => h.api.revocationFailure = _unavailable,
    open: (tester, h) async {
      final Finder restore = await _subscriptionAction(
        tester,
        'subscription-restore',
      );
      await h.controller.revokeDevice(h.api.devices.last);
      expect(h.controller.notice, isNotNull);
      await tester.pumpAndSettle();
      return restore;
    },
    row: _subscriptionRow,
    message: _billing,
  ),
  _Case(
    'locations, a favourite that is not saved',
    prepare: (h) => h.preferences.refuseFavorites = true,
    open: (tester, h) async {
      await tester.tap(find.byIcon(Icons.location_on_outlined).last);
      await tester.pumpAndSettle();
      await tester.enterText(
        find.byKey(const ValueKey('locations-search')),
        'Paris',
      );
      await tester.pumpAndSettle();
      return find.byKey(const ValueKey('favorite-location-city-07'));
    },
    row: find.byKey(const ValueKey('select-location-city-07')),
    message: (_) => const [('locations.favoriteSaveFailed', {})],
  ),
  _Case(
    'split tunnel, a choice that is not saved',
    prepare: (h) => h.tunnel.refuseExclusions = true,
    open: (tester, h) async {
      await _show(tester, SplitTunnelPage(controller: h.controller));
      return find.byKey(const ValueKey('split-tunnel-app-org.example.app12'));
    },
    message: (_) => const [('splitTunnel.saveFailed', {})],
  ),
  _awaitedReconnection,
  // Nothing can be reconnected until the list of servers is read again.
  _Case(
    'split tunnel, a choice while the server in use is no longer listed',
    prepare: _connectedTo('city-99'),
    open: _awaitedReconnection.open,
    after: (tester, _) async =>
        _inSight(tester, find.byKey(const ValueKey('split-tunnel-retry'))),
    message: (_) => const [
      ('notice.api.message', {'code': 'invalid_location'}),
    ],
  ),
  _Case(
    'account, an ad blocker choice that is not saved',
    prepare: (h) => h.api.settingFailure = _unavailable,
    open: (tester, h) async {
      await _openAccount(tester);
      return find.byKey(const ValueKey('ad-blocker-switch'));
    },
    message: (_) => const [
      ('adBlocker.title', {}),
      ('adBlocker.saveFailed', {}),
    ],
  ),
  _Case(
    'account, automatic reports that are not saved',
    prepare: (h) => h.preferences.refuseDiagnostics = true,
    open: (tester, h) async {
      await _openAccount(tester);
      return find.byKey(const ValueKey('automatic-diagnostics-toggle'));
    },
    message: (_) => const [
      ('diagnostics.automaticTitle', {}),
      ('diagnostics.preferenceFailed', {}),
    ],
  ),
  _Case(
    'diagnostics, a report that is not exported',
    open: (tester, h) async {
      await _show(tester, DiagnosticsPage(controller: h.controller));
      final Finder run = find.byKey(const ValueKey('run-diagnostics'));
      await _reach(tester, run);
      await tester.tap(run);
      await tester.pumpAndSettle();
      expect(h.controller.diagnosticReport, isNotNull);
      return find.byKey(const ValueKey('export-diagnostic-report'));
    },
    message: (_) => const [('diagnostics.exportFailed', {})],
  ),
  _Case(
    'diagnostics, a report that is not sent',
    open: (tester, h) async {
      await _show(tester, DiagnosticsPage(controller: h.controller));
      final Finder send = find.byKey(const ValueKey('diagnostics-send-report'));
      await _reach(tester, send);
      await tester.tap(send);
      await tester.pumpAndSettle();
      return find.byKey(const ValueKey('run-diagnostics'));
    },
    message: (_) => const [('diagnostics.failed', {})],
  ),
  for (final (int index, SmartDnsNode node) in _smartDnsNodes.indexed)
    if (const {0, 3, 5}.contains(index))
      _Case(
        'SmartDNS, server ${index + 1} of ${_smartDnsNodes.length} refused',
        prepare: (h) => h.api.settingFailure = const ApiException(
          statusCode: 409,
          errorCode: 'smartdns_node_unavailable',
        ),
        open: (tester, h) async {
          await _show(tester, SmartDnsPage(controller: h.controller));
          return find.byKey(ValueKey('smart-dns-node-${node.id}'));
        },
        message: (_) => const [
          ('locations.servers', {}),
          ('smartDns.nodeUnavailable', {}),
        ],
      ),
  _refusedSignIn(),
  _Case(
    'guest, a sign-in refused in its window',
    prepare: (h) => h.api
      ..account = _guest
      ..loginFailure = const ApiException(
        statusCode: 401,
        errorCode: 'invalid_credentials',
      ),
    open: (tester, h) async {
      unawaited(
        showDialog<void>(
          context: tester.element(find.byType(Scaffold).first),
          builder: (_) => AuthenticationDialog(controller: h.controller),
        ),
      );
      await tester.pumpAndSettle();
      await _fill(tester, _credentials);
      return find.byKey(const ValueKey('auth-login-submit'));
    },
    message: _notice,
  ),
  for (final (String reason, ApiException failure) in const [
    (
      'address already used',
      ApiException(statusCode: 409, errorCode: 'email_exists'),
    ),
    ('refusal', ApiException(statusCode: 422, errorCode: 'invalid_request')),
  ])
    _Case(
      'guest, an account that is not created ($reason)',
      prepare: (h) => h.api
        ..account = _guest
        ..claimFailure = failure,
      open: (tester, h) async {
        await _show(tester, GuestClaimPage(controller: h.controller));
        await _fill(tester, const {
          'guest-claim-email': 'user@example.test',
          'guest-claim-password': 'fixture password',
        });
        return find.byKey(const ValueKey('guest-claim-submit'));
      },
      message: (h) => [(h.controller.guestMessageKey!, const {})],
      long: true,
    ),
];

/// As many servers as the service has.
final _smartDnsNodes = <SmartDnsNode>[
  for (final (String city, String countryCode) in const [
    ('Londres', 'GB'),
    ('Philadelphie', 'US'),
    ('Paris', 'FR'),
    ('Francfort', 'DE'),
    ('Amsterdam', 'NL'),
    ('Madrid', 'ES'),
  ])
    SmartDnsNode(
      id: '${city.toLowerCase()}-01',
      displayName: city,
      countryCode: countryCode,
    ),
];

void _pageTest(
  String description,
  _Screen screen,
  double scale,
  String language,
  void Function(_PageFixture h)? prepare,
  Future<void> Function(WidgetTester tester, _PageFixture fixture) body,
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
    final fixture = _PageFixture()..preferences.language = language;
    prepare?.call(fixture);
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
  userId: 'page-user',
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

const _guest = UserProfile(userId: 'page-guest', identityKind: 'guest');

final _locations = <Location>[
  for (var index = 1; index <= 12; index++)
    Location(
      id: 'city-${'$index'.padLeft(2, '0')}',
      city: 'Paris',
      countryCode: 'FR',
      displayName: 'Paris ${'$index'.padLeft(2, '0')}',
      supportedProtocols: const {VpnProtocol.wireGuard, VpnProtocol.openVpn},
    ),
];

class _PageFixture {
  _PageFixture() {
    controller = VpnAppController(
      api: api,
      sessionStore: store,
      preferences: preferences,
      tunnel: tunnel,
      billingGateway: play,
      billingApi: billing,
      googleAuthOverride: _PageGoogle(),
      diagnostics: DiagnosticService(
        transport: _PageTransport(),
        baseUri: Uri.parse('https://fixture.invalid'),
        scheduleRetries: false,
        monotonicMilliseconds: () => 0,
      ),
    );
  }
  final play = _PagePlay();
  final billing = _PageBilling();
  final api = _PageApi();
  final store = _PageStore();
  final preferences = _PagePreferences();
  final tunnel = _PageTunnel();
  late final VpnAppController controller;
  Future<void> dispose() async {
    controller.dispose();
    await tunnel.events.close();
  }
}

/// Asks for the password of the account to link, and refuses it.
class _PageGoogle extends GoogleAuthController {
  @override
  GoogleAuthState state = const GoogleAuthState(
    step: GoogleAuthStep.linkRequired,
  );
  @override
  bool isBusy = false;
  @override
  bool get hasPendingIntent => isBusy;
  @override
  Future<void> begin(GoogleAuthPurpose purpose) async {}
  @override
  Future<void> linkWithPassword(String value) async {
    isBusy = true;
    notifyListeners();
    await Future<void>.delayed(const Duration(seconds: 1));
    isBusy = false;
    state = const GoogleAuthState(
      step: GoogleAuthStep.linkRequired,
      messageKey: 'google.invalidPassword',
    );
    notifyListeners();
  }
}

class _PagePlay implements PlayBillingGateway {
  List<PlayPurchase> owned = const [];
  @override
  Stream<PlayBillingEvent> get events => const Stream.empty();
  @override
  Future<List<PlaySubscriptionPlan>> queryPlans() async => const [
    PlaySubscriptionPlan(
      productId: 'premium',
      basePlanId: 'monthly',
      offerToken: 'fixture-monthly',
      formattedPrice: '4,79 €',
      currencyCode: 'EUR',
      billingPeriod: 'P1M',
      priceAmountMicros: 4790000,
    ),
  ];
  @override
  Future<List<PlayPurchase>> queryOwnedPurchases() async => owned;
  @override
  void dispose() {}
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _PageBilling implements BillingApiRepository {
  ApiFailure? failure;
  @override
  Future<BillingSubscription> getSubscription(String token) async {
    if (failure case final ApiFailure failure) throw failure;
    return const BillingSubscription(status: 'inactive', hasAccess: false);
  }

  @override
  Future<BillingPurchaseContext> getPurchaseContext(String token) async =>
      const BillingPurchaseContext(
        obfuscatedAccountId: 'opaque-owner',
        purchaseAllowed: true,
      );
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

/// Refuses every report.
class _PageTransport extends ApiHttpTransport {
  @override
  Future<ApiHttpResponse> send(ApiHttpRequest request) async =>
      ApiHttpResponse(statusCode: 400, headers: const {}, body: '{}');
}

class _PageApi
    implements
        VpnApiRepository,
        DnsFilterApiRepository,
        SmartDnsApiRepository,
        GuestApiRepository {
  UserProfile account = _profile;
  ApiFailure? accountFailure;
  ApiFailure? revocationFailure;
  ApiFailure? loginFailure;
  ApiFailure? claimFailure;

  /// Of a change of the ad blocker or of the SmartDNS server.
  ApiFailure? settingFailure;
  final List<VpnDevice> devices = [
    for (final String name in const ['device-1', 'device-2', 'device-3'])
      VpnDevice(
        deviceId: name,
        name: 'Téléphone $name',
        location: null,
        createdAt: DateTime.utc(2026, 12),
      ),
  ];

  /// How long the service says nothing before that failure.
  Duration? silence;

  @override
  Future<UserProfile> me(String token) async {
    if (silence case final Duration wait) await Future<void>.delayed(wait);
    if (accountFailure case final ApiFailure failure) throw failure;
    return account;
  }

  @override
  Future<DnsFilterSettings> dnsFilter(String token) async =>
      const DnsFilterSettings(adBlocking: false, available: true);
  @override
  Future<DnsFilterSettings> updateDnsFilter({
    required String token,
    required bool adBlocking,
  }) async => throw settingFailure!;
  @override
  Future<SmartDnsStatus> smartDns(String token) async => SmartDnsStatus(
    available: true,
    eligible: true,
    dnsServers: const ['192.0.2.10', '192.0.2.11'],
    ip: '198.51.100.7',
    currentIp: '198.51.100.7',
    changesLeft: 3,
    effectiveNode: _smartDnsNodes.first,
    defaultNode: _smartDnsNodes.first,
    nodes: _smartDnsNodes,
    services: const ['Netflix', 'BBC iPlayer'],
  );
  @override
  Future<SmartDnsStatus> chooseSmartDnsNode({
    required String token,
    required String node,
  }) async => throw settingFailure!;

  @override
  Future<List<Location>> locations() async => _locations;
  @override
  Future<DeviceList> listDevices(String token) async =>
      DeviceList(limit: 5, devices: devices);
  @override
  Future<void> revokeDevice({
    required String token,
    required String deviceId,
  }) async {
    if (revocationFailure case final ApiFailure failure) throw failure;
  }

  @override
  Future<AuthSession> login({
    required String email,
    required String password,
  }) async => throw loginFailure!;
  @override
  Future<GuestClaimResult> claimGuestAccount({
    required String token,
    required String email,
    required String password,
  }) async => throw claimFailure!;
  @override
  Future<void> logout(String token) async {}
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _PageStore implements SecureSessionStore {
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
  Future<String?> readCurrentDeviceId({required String userId}) async =>
      'device-1';
  @override
  Future<DeviceLocationMigration?> readLocationMigration({
    required String userId,
    required String deviceId,
  }) async => null;
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _PagePreferences
    implements
        AppPreferenceStore,
        FavoriteLocationStore,
        DiagnosticPreferenceStore {
  String language = 'fr';
  bool refuseFavorites = false;
  bool refuseDiagnostics = false;
  @override
  Future<bool> readAutomaticDiagnostics({required String userId}) async =>
      false;
  @override
  Future<void> writeAutomaticDiagnostics(String? userId) async {
    if (refuseDiagnostics) {
      throw const NativeVpnException('secure_storage_write_failed');
    }
  }

  @override
  Future<String?> readThemeMode() async => null;
  @override
  Future<String?> readLocale() async => language;
  @override
  Future<String?> readSelectedProtocol() async => null;
  @override
  Future<String?> readSelectedLocation() async => null;
  @override
  Future<bool?> readVerificationNeeded({required String userId}) async => false;
  @override
  Future<Set<String>> readFavoriteLocations() async => <String>{};
  @override
  Future<void> writeFavoriteLocations(Set<String> locationIds) async {
    if (refuseFavorites) {
      throw const NativeVpnException('secure_storage_write_failed');
    }
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _PageTunnel
    implements
        VpnTunnelGateway,
        PreparedVpnGateway,
        OfflinePreparedGateway,
        SplitTunnelGateway,
        DiagnosticPlatformGateway {
  final events = StreamController<VpnRuntimeState>.broadcast();
  VpnRuntimeState state = const VpnRuntimeState(phase: VpnRuntimePhase.idle);
  PreparedTarget? target;

  /// Published by native code with the start that fails, or with the VPN
  /// permission it does not obtain.
  String? startFailure;
  String? refusal;
  bool refuseExclusions = false;

  /// Until it completes, Android answers nothing about the VPN permission.
  Completer<void>? permission;

  void emit(VpnRuntimeState next) {
    state = next;
    events.add(next);
  }

  @override
  Stream<VpnRuntimeState> get states => events.stream;
  @override
  Future<VpnRuntimeState> getState() async => state;
  @override
  Future<VpnRuntimeState> diagnosticSnapshot() async => state;
  @override
  Future<Map<String, Object?>> diagnosticMetadata() async => const {
    'app_version': '1.0.0',
    'app_build': 1,
  };
  @override
  Future<bool> exportDiagnosticReport(String json) async =>
      throw const NativeVpnException('diagnostic_export_failed');
  @override
  Future<bool> requestVpnPermission() async {
    await permission?.future;
    if (refusal case final String code) {
      emit(
        VpnRuntimeState(
          phase: VpnRuntimePhase.error,
          messageCode: code,
          noTunnelLeft: true,
        ),
      );
      return false;
    }
    return true;
  }

  @override
  Future<PreparedTarget?> readPreparedTarget({
    required ProtocolPreference preference,
    String? locationId,
  }) async => target;
  @override
  Future<bool> hasCachedProfile({
    required String accountId,
    required String deviceId,
    required String locationId,
    required bool amnezia,
  }) async => false;
  @override
  Future<OpenVpnRevocationResult?> getOpenVpnRevocation({
    required String accountId,
    required String deviceId,
  }) async => null;
  @override
  Future<void> connectPreparedProfile({
    required String accountId,
    required String deviceId,
    required String locationId,
    required ProtocolPreference preference,
  }) async {
    if (startFailure case final String code) {
      // No tunnel is left, but Android keeps the VPN host of that start.
      emit(
        VpnRuntimeState(
          phase: VpnRuntimePhase.error,
          protocol: VpnProtocol.wireGuard,
          messageCode: code,
          noTunnelLeft: true,
          hostWithoutTunnel: true,
        ),
      );
      throw NativeVpnException(code);
    }
  }

  @override
  Future<Set<String>> readExcludedApps() async => <String>{};
  @override
  Future<void> writeExcludedApps(Set<String> packageNames) async {
    if (refuseExclusions) {
      throw const NativeVpnException('secure_storage_write_failed');
    }
  }

  @override
  Future<List<InstalledApp>> launchableApps() async => [
    for (var index = 1; index <= 30; index++)
      InstalledApp(
        packageName: 'org.example.app${'$index'.padLeft(2, '0')}',
        label: 'Application ${'$index'.padLeft(2, '0')}',
      ),
  ];
  @override
  Future<Uint8List?> appIcon(String packageName, int sizePx) async => null;
  @override
  Future<void> disconnect() async =>
      emit(const VpnRuntimeState(phase: VpnRuntimePhase.idle));
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
