import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_theme.dart';
import 'package:fuzevpn_android/core/device_profile.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/app_localization_delegates.dart';
import 'package:fuzevpn_android/l10n/generated/app_localizations.dart';
import 'package:fuzevpn_android/widgets/external_link.dart';
import 'package:fuzevpn_android/widgets/television_remote.dart';

import '../support/television_reading.dart';

const _launcher = MethodChannel('plugins.flutter.io/url_launcher');
final _url = Uri.parse('https://fuzevpn.com/fr/privacy.html#rights-deletion');

void main() {
  for (final throws in [false, true]) {
    testWidgets('failed external link offers a copy (exception=$throws)', (
      tester,
    ) async {
      final launches = <Map<Object?, Object?>>[];
      String? copied;
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        _launcher,
        (call) async {
          if (call.method != 'launch') return null;
          launches.add(call.arguments as Map<Object?, Object?>);
          if (throws) throw PlatformException(code: 'no_browser');
          return false;
        },
      );
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        SystemChannels.platform,
        (call) async {
          if (call.method == 'Clipboard.setData') {
            copied =
                (call.arguments as Map<Object?, Object?>)['text'] as String;
          }
          return null;
        },
      );
      addTearDown(() {
        tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
          _launcher,
          null,
        );
        tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
          SystemChannels.platform,
          null,
        );
      });
      await tester.pumpWidget(_testApp());
      await tester.tap(find.byKey(const ValueKey('open-link')));
      await tester.pumpAndSettle();
      expect(launches.single['url'], _url.toString());
      expect(launches.single['useWebView'], isFalse);
      expect(find.byType(AlertDialog), findsOneWidget);
      expect(
        find.widgetWithText(SelectableText, _url.toString()),
        findsOneWidget,
      );
      // A TV has no browser: a phone scans the same address.
      expect(find.byKey(const ValueKey('external-link-qr')), findsOneWidget);
      expect(
        find.text(
          'Ou scannez ce code avec votre téléphone pour ouvrir le lien.',
        ),
        findsOneWidget,
      );
      await tester.tap(find.byKey(const ValueKey('copy-external-link')));
      await tester.pumpAndSettle();
      expect(copied, _url.toString());
      expect(find.text('Lien copié'), findsOneWidget);
      expect(tester.takeException(), isNull);
    });
  }

  testWidgets('clipboard refusal keeps the address available at large text', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(320, 640);
    tester.view.devicePixelRatio = 1;
    tester.platformDispatcher.textScaleFactorTestValue = 2;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
      _launcher,
      (_) async => false,
    );
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
      SystemChannels.platform,
      (call) async {
        if (call.method == 'Clipboard.setData') {
          throw PlatformException(code: 'clipboard_unavailable');
        }
        return null;
      },
    );
    addTearDown(() {
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        _launcher,
        null,
      );
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        SystemChannels.platform,
        null,
      );
    });
    await tester.pumpWidget(_testApp(locale: const Locale('ar')));
    await tester.tap(find.byKey(const ValueKey('open-link')));
    await tester.pumpAndSettle();
    expect(
      Directionality.of(tester.element(find.byType(AlertDialog))),
      TextDirection.rtl,
    );
    await tester.tap(find.byKey(const ValueKey('copy-external-link')));
    await tester.pumpAndSettle();
    final localizations = AppLocalizations.of(
      tester.element(find.byType(AlertDialog)),
    );
    expect(find.text(localizations.externalLink_copyFailed), findsOneWidget);
    expect(
      find.widgetWithText(SelectableText, _url.toString()),
      findsOneWidget,
    );
    expect(tester.takeException(), isNull);
  });

  testWidgets('a TV shows the address and its code without launching', (
    tester,
  ) async {
    // A 1080p TV inside its safe margins: 864 x 486 dp.
    tester.view.physicalSize = const Size(1728, 972);
    tester.view.devicePixelRatio = 2;
    addTearDown(tester.view.reset);
    var launches = 0;
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(_launcher, (
      _,
    ) async {
      launches++;
      // Android TV's browser stub accepts every link and shows nothing.
      return true;
    });
    addTearDown(
      () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        _launcher,
        null,
      ),
    );
    await tester.pumpWidget(
      _testApp(device: const DeviceProfile(television: true)),
    );
    await tester.tap(find.byKey(const ValueKey('open-link')));
    await tester.pumpAndSettle();
    expect(launches, 0);
    expect(
      find.text('Ouvrez ce lien sur votre téléphone ou votre ordinateur.'),
      findsOneWidget,
    );
    expect(find.textContaining('Impossible d’ouvrir ce lien'), findsNothing);
    expect(find.byKey(const ValueKey('external-link-qr')), findsOneWidget);
    expect(
      find.widgetWithText(SelectableText, _url.toString()),
      findsOneWidget,
    );
    // A remote cannot scroll to text: the explanation shows without scrolling.
    final Rect visible = tester.getRect(
      find
          .descendant(
            of: find.byType(AlertDialog),
            matching: find.byType(Scrollable),
          )
          .first,
    );
    final Rect scan = tester.getRect(
      find.text('Ou scannez ce code avec votre téléphone pour ouvrir le lien.'),
    );
    expect(visible.top <= scan.top && scan.bottom <= visible.bottom, isTrue);
    expect(tester.takeException(), isNull);
  });

  group('a TV remote', () {
    final qr = find.byKey(const ValueKey('external-link-qr'));

    /// Opens the dialog and presses down until its last action, noting whether
    /// the whole code stood still on screen on the way.
    Future<bool> readCode(
      WidgetTester tester, {
      required Locale locale,
      required double scale,
    }) async {
      tester.view.physicalSize = const Size(1728, 972);
      tester.view.devicePixelRatio = 2;
      addTearDown(tester.view.reset);
      await tester.pumpWidget(
        _testApp(
          locale: locale,
          scale: scale,
          device: const DeviceProfile(television: true),
        ),
      );
      await tester.tap(find.byKey(const ValueKey('open-link')));
      await tester.pumpAndSettle();
      final copy = AppLocalizations.of(
        tester.element(find.byType(AlertDialog)),
      );
      final reader = RemoteReader(tester, <Finder>[
        find.text(copy.externalLink_elsewhere),
        find.text(copy.externalLink_scan),
      ]);
      bool whole() {
        final Rect shown = shownArea(tester, tester.element(qr));
        final Rect code = tester.getRect(qr);
        return code.top >= shown.top && code.bottom <= shown.bottom;
      }

      var seen = whole();
      final action = find.byKey(const ValueKey('copy-external-link'));
      final close = find.widgetWithText(TextButton, copy.action_close);
      for (
        var press = 0;
        press < 20 && !focusIsIn(action) && !focusIsIn(close);
        press++
      ) {
        await reader.press(LogicalKeyboardKey.arrowDown);
        seen = seen || whole();
      }
      expect(focusIsIn(action) || focusIsIn(close), isTrue);
      expect(reader.unread, isEmpty);
      expect(tester.takeException(), isNull);
      return seen;
    }

    for (final double scale in <double>[1, 1.5, 2]) {
      testWidgets('stops on the whole code at ${scale * 100}%', (tester) async {
        expect(
          await readCode(tester, locale: const Locale('fr'), scale: scale),
          isTrue,
        );
        // Back up from the actions, it stops there again.
        final reader = RemoteReader(tester, const <Finder>[]);
        await reader.pressTo(
          find.byKey(const ValueKey('external-link-qr-stop')),
          arrow: LogicalKeyboardKey.arrowUp,
        );
        final Rect shown = shownArea(tester, tester.element(qr));
        final Rect code = tester.getRect(qr);
        expect(code.top, greaterThanOrEqualTo(shown.top));
        expect(code.bottom, lessThanOrEqualTo(shown.bottom));
        expect(code.size, const Size.square(144));
      });
    }

    for (final language in AppLanguages.all) {
      testWidgets('shows the whole code at 200% in ${language.tag}', (
        tester,
      ) async {
        expect(
          await readCode(tester, locale: language.locale, scale: 2),
          isTrue,
        );
      });
    }

    testWidgets('a phone does not stop on the code', (tester) async {
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        _launcher,
        (_) async => false,
      );
      addTearDown(
        () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
          _launcher,
          null,
        ),
      );
      await tester.pumpWidget(_testApp());
      await tester.tap(find.byKey(const ValueKey('open-link')));
      await tester.pumpAndSettle();
      expect(qr, findsOneWidget);
      expect(find.byKey(const ValueKey('external-link-qr-stop')), findsNothing);
    });
  });

  testWidgets('successful launch needs no fallback', (tester) async {
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
      _launcher,
      (_) async => true,
    );
    addTearDown(
      () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        _launcher,
        null,
      ),
    );
    await tester.pumpWidget(_testApp());
    await tester.tap(find.byKey(const ValueKey('open-link')));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);
    expect(tester.takeException(), isNull);
  });

  testWidgets('a late launch refusal cannot reopen a disposed page', (
    tester,
  ) async {
    final result = Completer<bool>();
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
      _launcher,
      (_) => result.future,
    );
    addTearDown(
      () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        _launcher,
        null,
      ),
    );
    await tester.pumpWidget(_testApp());
    await tester.tap(find.byKey(const ValueKey('open-link')));
    await tester.pump();
    await tester.pumpWidget(const SizedBox.shrink());
    result.complete(false);
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);
    expect(tester.takeException(), isNull);
  });
}

Widget _testApp({
  Locale locale = const Locale('fr'),
  DeviceProfile device = DeviceProfile.handheld,
  double scale = 1,
}) => MaterialApp(
  locale: locale,
  supportedLocales: AppLanguages.supportedLocales,
  localeListResolutionCallback: AppLanguages.resolve,
  localizationsDelegates: AppLocalizationDelegates.all,
  theme: FuzeVpnTheme.light(),
  builder: (context, child) => DeviceProfileScope(
    profile: device,
    child: device.television
        ? MediaQuery(
            data: MediaQuery.of(
              context,
            ).copyWith(textScaler: TextScaler.linear(scale)),
            child: TelevisionRemote(child: child!),
          )
        : child!,
  ),
  home: Scaffold(
    body: Builder(
      builder: (context) => Center(
        child: TextButton(
          key: const ValueKey('open-link'),
          onPressed: () => openExternalLink(context, _url),
          child: const Text('Open'),
        ),
      ),
    ),
  ),
);
