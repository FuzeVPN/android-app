// SPDX-License-Identifier: MPL-2.0

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_theme.dart';
import 'package:fuzevpn_android/core/device_profile.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/app_localization_delegates.dart';
import 'package:fuzevpn_android/l10n/generated/app_localizations.dart';
import 'package:fuzevpn_android/native_vpn_bridge.dart';
import 'package:fuzevpn_android/widgets/television_remote.dart';
import 'package:fuzevpn_android/widgets/vpn_disclosure_dialog.dart';

import '../support/television_reading.dart';

void main() {
  testWidgets('only explicit acceptance grants disclosure consent', (
    tester,
  ) async {
    final result = _Decision();
    await _mount(tester, result);
    await _open(tester);
    expect(result.accepted, isNull);
    expect(result.completed, 0);
    await tester.tap(find.byKey(const ValueKey('vpn-disclosure-accept')));
    await tester.pumpAndSettle();
    expect(result.accepted, isTrue);
    expect(result.completed, 1);
    expect(find.byType(VpnDisclosureDialog), findsNothing);
  });

  for (final dismissal in <String>['decline', 'back', 'outside']) {
    testWidgets('$dismissal refuses and a new attempt shows the mention', (
      tester,
    ) async {
      final result = _Decision();
      await _mount(tester, result);
      await _open(tester);
      switch (dismissal) {
        case 'decline':
          await tester.tap(
            find.byKey(const ValueKey('vpn-disclosure-decline')),
          );
        case 'back':
          await tester.binding.handlePopRoute();
        case 'outside':
          await tester.tapAt(const Offset(1, 1));
      }
      await tester.pumpAndSettle();
      expect(result.accepted, isFalse);
      expect(result.completed, 1);
      expect(find.byType(VpnDisclosureDialog), findsNothing);
      await _open(tester);
      expect(find.byType(VpnDisclosureDialog), findsOneWidget);
      // Reopening itself is not a second consent decision.
      expect(result.completed, 1);
      await tester.tap(find.byKey(const ValueKey('vpn-disclosure-decline')));
      await tester.pumpAndSettle();
      expect(result.accepted, isFalse);
      expect(result.completed, 2);
    });
  }

  testWidgets('a dialog removed with its navigator refuses', (tester) async {
    final result = _Decision();
    final scope = ValueNotifier<int>(0);
    addTearDown(scope.dispose);
    await tester.pumpWidget(
      ValueListenableBuilder<int>(
        valueListenable: scope,
        builder: (context, value, _) => MaterialApp(
          // A new key replaces the navigator, as a new root page does.
          key: ValueKey<int>(value),
          locale: const Locale('fr'),
          localizationsDelegates: AppLocalizationDelegates.all,
          supportedLocales: AppLanguages.supportedLocales,
          home: Scaffold(
            body: Builder(
              builder: (context) => TextButton(
                key: const ValueKey('open-vpn-disclosure'),
                onPressed: () async {
                  result.accepted = await showVpnDisclosureDialog(context);
                  result.completed += 1;
                },
                child: const Text('Open'),
              ),
            ),
          ),
        ),
      ),
    );
    await _open(tester);
    scope.value = 1;
    await tester.pumpAndSettle();
    expect(find.byType(VpnDisclosureDialog), findsNothing);
    expect(result.accepted, isFalse);
    expect(result.completed, 1);
    await _open(tester);
    await tester.tap(find.byKey(const ValueKey('vpn-disclosure-accept')));
    await tester.pumpAndSettle();
    expect(result.accepted, isTrue);
    expect(result.completed, 2);
  });

  testWidgets('a dialog whose navigator leaves before it is built refuses', (
    tester,
  ) async {
    final scope = ValueNotifier<int>(0);
    addTearDown(scope.dispose);
    await tester.pumpWidget(
      ValueListenableBuilder<int>(
        valueListenable: scope,
        builder: (context, value, _) => MaterialApp(
          key: ValueKey<int>(value),
          locale: const Locale('fr'),
          localizationsDelegates: AppLocalizationDelegates.all,
          supportedLocales: AppLanguages.supportedLocales,
          home: const Scaffold(body: SizedBox.expand()),
        ),
      ),
    );
    bool? accepted;
    unawaited(
      showVpnDisclosureDialog(
        tester.element(find.byType(Scaffold)),
      ).then((bool value) => accepted = value),
    );
    // The same frame replaces the root page: the dialog is never built.
    scope.value = 1;
    await tester.pumpAndSettle();
    expect(find.byType(VpnDisclosureDialog), findsNothing);
    expect(accepted, isFalse);
  });

  testWidgets('a permission request whose dialog left with its navigator '
      'does not hold the next one', (tester) async {
    const channel = MethodChannel('test.vpn_disclosure_navigator');
    final methods = <String>[];
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (
      call,
    ) async {
      methods.add(call.method);
      if (call.method == 'getVpnDisclosureStatus') {
        return {'accepted': false, 'android_permission': false};
      }
      if (call.method == 'requestVpnPermission') return true;
      throw StateError('Unexpected native operation');
    });
    addTearDown(
      () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        channel,
        null,
      ),
    );
    final scope = ValueNotifier<int>(0);
    addTearDown(scope.dispose);
    var navigator = GlobalKey<NavigatorState>();
    final bridge = NativeVpnBridge(
      channel: channel,
      confirmVpnUse: () async {
        final context = navigator.currentContext;
        if (context == null) return false;
        return showVpnDisclosureDialog(context);
      },
    );
    await tester.pumpWidget(
      ValueListenableBuilder<int>(
        valueListenable: scope,
        builder: (context, value, _) => MaterialApp(
          key: ValueKey<int>(value),
          navigatorKey: navigator,
          locale: const Locale('fr'),
          localizationsDelegates: AppLocalizationDelegates.all,
          supportedLocales: AppLanguages.supportedLocales,
          home: const Scaffold(body: SizedBox.expand()),
        ),
      ),
    );
    Object? firstOutcome;
    unawaited(
      bridge.requestVpnPermission().then<void>(
        (bool granted) => firstOutcome = granted,
        onError: (Object error) => firstOutcome = error,
      ),
    );
    await tester.pumpAndSettle();
    expect(find.byType(VpnDisclosureDialog), findsOneWidget);
    // A session end during the first connection: another root page.
    navigator = GlobalKey<NavigatorState>();
    scope.value = 1;
    await tester.pumpAndSettle();
    expect(firstOutcome, isA<VpnDisclosureCancelled>());
    expect(methods, <String>['getVpnDisclosureStatus']);

    final Future<bool> second = bridge.requestVpnPermission();
    await tester.pumpAndSettle();
    expect(find.byType(VpnDisclosureDialog), findsOneWidget);
    await tester.tap(find.byKey(const ValueKey('vpn-disclosure-accept')));
    await tester.pumpAndSettle();
    expect(await second, isTrue);
    expect(methods, <String>[
      'getVpnDisclosureStatus',
      'getVpnDisclosureStatus',
      'requestVpnPermission',
    ]);
  });

  testWidgets('opening the privacy notice does not grant consent', (
    tester,
  ) async {
    const launcher = MethodChannel('plugins.flutter.io/url_launcher');
    final opened = <String>[];
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(launcher, (
      call,
    ) async {
      if (call.method == 'launch') {
        opened.add((call.arguments as Map)['url'] as String);
        return true;
      }
      return null;
    });
    addTearDown(
      () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        launcher,
        null,
      ),
    );
    final result = _Decision();
    await _mount(tester, result);
    await _open(tester);
    final privacy = find.byKey(const ValueKey('vpn-disclosure-privacy'));
    await tester.ensureVisible(privacy);
    await tester.pumpAndSettle();
    await tester.tap(privacy);
    await tester.pumpAndSettle();
    expect(opened, <String>['https://fuzevpn.com/fr/privacy.html']);
    expect(result.accepted, isNull);
    expect(result.completed, 0);
    expect(find.byType(VpnDisclosureDialog), findsOneWidget);
    await tester.tap(find.byKey(const ValueKey('vpn-disclosure-decline')));
    await tester.pumpAndSettle();
    expect(result.accepted, isFalse);
    expect(tester.takeException(), isNull);
  });

  for (final size in const <Size>[
    Size(320, 640),
    Size(411, 915),
    Size(800, 1280),
    Size(1920, 1080),
    Size(800, 400),
  ]) {
    for (final dark in <bool>[false, true]) {
      for (final scale in <double>[1, 2]) {
        testWidgets('disclosure ${size.width}x${size.height}dp '
            '${dark ? "dark RTL" : "light LTR"} at ${scale * 100}%', (
          tester,
        ) async {
          _configure(tester, size);
          final result = _Decision();
          await _mount(
            tester,
            result,
            dark: dark,
            scale: scale,
            locale: dark ? const Locale('ar') : const Locale('fr'),
          );
          await _open(tester);
          final dialog = find.byType(VpnDisclosureDialog);
          final context = tester.element(dialog);
          expect(
            Directionality.of(context),
            dark ? TextDirection.rtl : TextDirection.ltr,
          );
          expect(MediaQuery.textScalerOf(context).scale(1), scale);
          final safe = Rect.fromLTRB(8, 24, size.width - 8, size.height - 24);
          final panel = tester.getRect(
            find.byKey(const ValueKey('vpn-disclosure-panel')),
          );
          expect(panel.width, lessThanOrEqualTo(480));
          _expectInside(panel, safe);
          for (final key in <String>[
            'vpn-disclosure-accept',
            'vpn-disclosure-decline',
          ]) {
            final action = find.byKey(ValueKey(key));
            _expectInside(tester.getRect(action), safe);
            expect(action.hitTestable(), findsOneWidget);
            expect(tester.getSize(action).height, greaterThanOrEqualTo(48));
          }
          final scroll = find.byKey(const ValueKey('vpn-disclosure-scroll'));
          for (final key in <String>[
            'vpn-disclosure-data',
            'vpn-disclosure-status',
            'vpn-disclosure-privacy',
          ]) {
            final item = find.byKey(ValueKey(key));
            await tester.ensureVisible(item);
            await tester.pumpAndSettle();
            final viewport = tester.getRect(scroll);
            expect(tester.getRect(item).overlaps(viewport), isTrue);
          }
          expect(result.completed, 0);
          expect(tester.takeException(), isNull);
          await tester.tap(
            find.byKey(const ValueKey('vpn-disclosure-decline')),
          );
          await tester.pumpAndSettle();
          expect(result.accepted, isFalse);
        });
      }
    }
  }

  group('on a TV, the arrows alone show the whole mention', () {
    // A 1080p TV inside its safe margins: 864 x 486 dp.
    void configureTelevision(WidgetTester tester) {
      tester.view.physicalSize = const Size(1728, 972);
      tester.view.devicePixelRatio = 2;
      addTearDown(tester.view.reset);
    }

    final paragraphs = <Finder>[
      for (final part in <String>['title', 'body', 'data', 'status'])
        find.byKey(ValueKey('vpn-disclosure-$part')),
    ];
    final accept = find.byKey(const ValueKey('vpn-disclosure-accept'));
    final privacy = find.byKey(const ValueKey('vpn-disclosure-privacy'));

    for (final scale in <double>[1, 1.5, 2]) {
      testWidgets('before the consent, then back up, at ${scale * 100}%', (
        tester,
      ) async {
        configureTelevision(tester);
        final result = _Decision();
        await _mount(tester, result, scale: scale, television: true);
        await _open(tester);
        final down = RemoteReader(tester, paragraphs);
        final int presses = await down.pressTo(accept);
        expect(down.unread, isEmpty, reason: 'consent reached in $presses');

        // Back up from the consent, nothing is skipped either.
        final up = RemoteReader(tester, paragraphs);
        await up.pressTo(privacy, arrow: LogicalKeyboardKey.arrowUp);
        for (var press = 0; press < 20; press++) {
          await up.press(LogicalKeyboardKey.arrowUp);
        }
        expect(up.unread, isEmpty);

        // OK consents only from the consent button.
        expect(result.completed, 0);
        await up.pressTo(accept);
        await tester.sendKeyEvent(LogicalKeyboardKey.select);
        await tester.pumpAndSettle();
        expect(result.accepted, isTrue);
        expect(tester.takeException(), isNull);
      });
    }

    for (final language in AppLanguages.all) {
      testWidgets('in ${language.tag} at 200%', (tester) async {
        configureTelevision(tester);
        await _mount(
          tester,
          _Decision(),
          scale: 2,
          locale: language.locale,
          television: true,
        );
        await _open(tester);
        final reader = RemoteReader(tester, paragraphs);
        await reader.pressTo(accept);
        expect(reader.unread, isEmpty);
        expect(tester.takeException(), isNull);
      });
    }
  });

  for (final language in AppLanguages.all) {
    testWidgets(
      'translated disclosure actions fit at 320dp 200% in ${language.tag}',
      (tester) async {
        _configure(tester, const Size(320, 640));
        final result = _Decision();
        await _mount(tester, result, scale: 2, locale: language.locale);
        await _open(tester);
        final copy = AppLocalizations.of(
          tester.element(find.byType(VpnDisclosureDialog)),
        );
        expect(copy.vpnDisclosure_title.trim(), isNotEmpty);
        expect(copy.vpnDisclosure_body.trim(), isNotEmpty);
        expect(copy.vpnDisclosure_dataBody.trim(), isNotEmpty);
        expect(copy.vpnDisclosure_statusBody.trim(), isNotEmpty);
        for (final label in <String>[
          copy.vpnDisclosure_accept,
          copy.vpnDisclosure_decline,
        ]) {
          final action = find.text(label);
          expect(action.hitTestable(), findsOneWidget);
          _expectInside(
            tester.getRect(action),
            const Rect.fromLTRB(8, 24, 312, 616),
          );
        }
        expect(tester.takeException(), isNull);
        await tester.tap(find.byKey(const ValueKey('vpn-disclosure-decline')));
        await tester.pumpAndSettle();
        expect(result.accepted, isFalse);
      },
    );
  }
}

class _Decision {
  bool? accepted;
  int completed = 0;
}

Future<void> _mount(
  WidgetTester tester,
  _Decision result, {
  bool dark = false,
  double scale = 1,
  Locale locale = const Locale('fr'),
  bool television = false,
}) async {
  await tester.pumpWidget(
    MaterialApp(
      theme: dark ? FuzeVpnTheme.dark() : FuzeVpnTheme.light(),
      locale: locale,
      localizationsDelegates: AppLocalizationDelegates.all,
      supportedLocales: AppLanguages.supportedLocales,
      builder: (context, child) => MediaQuery(
        data: MediaQuery.of(
          context,
        ).copyWith(textScaler: TextScaler.linear(scale)),
        child: television
            ? DeviceProfileScope(
                profile: const DeviceProfile(television: true),
                child: TelevisionRemote(child: child!),
              )
            : child!,
      ),
      home: Scaffold(
        body: Builder(
          builder: (context) => Center(
            child: TextButton(
              key: const ValueKey('open-vpn-disclosure'),
              onPressed: () async {
                result.accepted = await showVpnDisclosureDialog(context);
                result.completed += 1;
              },
              child: const Text('Open'),
            ),
          ),
        ),
      ),
    ),
  );
  await tester.pumpAndSettle();
}

Future<void> _open(WidgetTester tester) async {
  await tester.tap(find.byKey(const ValueKey('open-vpn-disclosure')));
  await tester.pumpAndSettle();
  expect(find.byType(VpnDisclosureDialog), findsOneWidget);
}

void _configure(WidgetTester tester, Size size) {
  tester.view.devicePixelRatio = 1;
  tester.view.physicalSize = size;
  tester.view.viewPadding = const FakeViewPadding(
    left: 8,
    top: 24,
    right: 8,
    bottom: 24,
  );
  tester.view.padding = const FakeViewPadding(
    left: 8,
    top: 24,
    right: 8,
    bottom: 24,
  );
  addTearDown(tester.view.reset);
}

void _expectInside(Rect rect, Rect bounds) {
  expect(rect.left, greaterThanOrEqualTo(bounds.left));
  expect(rect.top, greaterThanOrEqualTo(bounds.top));
  expect(rect.right, lessThanOrEqualTo(bounds.right));
  expect(rect.bottom, lessThanOrEqualTo(bounds.bottom));
}
