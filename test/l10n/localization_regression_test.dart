import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/l10n/app_copy.dart';
import 'package:fuzevpn_android/l10n/app_formats.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/app_localization_delegates.dart';
import 'package:fuzevpn_android/l10n/generated/app_localizations.dart';
import 'package:fuzevpn_android/widgets/country_flag.dart';
import 'package:fuzevpn_android/widgets/language_settings.dart';
import 'package:fuzevpn_android/widgets/television_remote.dart';

import '../support/television_reading.dart';

void main() {
  test('formatting retains regions without adding translation choices', () {
    expect(AppLanguages.all, hasLength(70));
    expect(AppLanguages.supportedLocales, hasLength(70));
    expect(
      AppLanguages.resolve([const Locale('en', 'GB')], []),
      const Locale('en'),
    );
    expect(
      AppLanguages.formattingLocale(const Locale('en'), const [
        Locale('he', 'IL'),
        Locale('en', 'GB'),
      ]),
      const Locale('en', 'GB'),
    );
    expect(
      AppLanguages.formattingLocale(const Locale('en', 'US'), const [
        Locale('en', 'GB'),
      ]),
      const Locale('en', 'US'),
    );
    expect(
      AppLanguages.formattingLocale(const Locale('fr'), const [
        Locale('fr', 'CA'),
      ]),
      const Locale('fr', 'CA'),
    );
    expect(
      AppLanguages.formattingLocale(const Locale('en'), const [
        Locale('fr', 'FR'),
      ]),
      const Locale('en'),
    );
    expect(
      AppLanguages.formattingLocale(
        const Locale.fromSubtags(languageCode: 'zh', scriptCode: 'Hant'),
        const [Locale('zh', 'CN'), Locale('zh', 'TW')],
      ),
      const Locale.fromSubtags(
        languageCode: 'zh',
        scriptCode: 'Hant',
        countryCode: 'TW',
      ),
    );
  });

  for (final (region, numeric, written) in [
    ('GB', '02/11/2026', '2 November 2026'),
    ('US', '11/2/2026', 'November 2, 2026'),
  ]) {
    testWidgets('system en-$region retains regional date conventions', (
      tester,
    ) async {
      tester.platformDispatcher.localesTestValue = [Locale('en', region)];
      addTearDown(tester.platformDispatcher.clearLocalesTestValue);
      await tester.pumpWidget(
        MaterialApp(
          supportedLocales: AppLanguages.supportedLocales,
          localeListResolutionCallback: AppLanguages.resolve,
          localizationsDelegates: AppLocalizationDelegates.all,
          home: Builder(
            builder: (context) => Text(
              '${AppFormats.date(context, DateTime(2026, 11, 2))}\n'
              '${AppFormats.longDate(context, DateTime(2026, 11, 2))}',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.text('$numeric\n$written'), findsOneWidget);
      expect(tester.takeException(), isNull);
    });
  }

  testWidgets('a time follows the clock of the language, or the 24-hour one '
      'asked for in the device settings', (tester) async {
    Future<String> shown(Locale locale, {required bool always24}) async {
      late String text;
      await tester.pumpWidget(
        MaterialApp(
          locale: locale,
          supportedLocales: AppLanguages.supportedLocales,
          localizationsDelegates: AppLocalizationDelegates.all,
          builder: (context, child) => MediaQuery(
            data: MediaQuery.of(
              context,
            ).copyWith(alwaysUse24HourFormat: always24),
            child: child!,
          ),
          home: Builder(
            builder: (context) {
              text = AppFormats.dayAndTime(
                context,
                DateTime(2026, 11, 2, 16, 5),
              );
              return const SizedBox();
            },
          ),
        ),
      );
      await tester.pumpAndSettle();
      return text;
    }

    tester.platformDispatcher.localesTestValue = const [Locale('en', 'US')];
    addTearDown(tester.platformDispatcher.clearLocalesTestValue);
    const en = Locale('en');
    // The space before PM depends on the date data.
    expect(
      await shown(en, always24: false),
      matches(RegExp(r'^November 2 4:05\sPM$')),
    );
    expect(await shown(en, always24: true), 'November 2 16:05');
    const fr = Locale('fr');
    expect(await shown(fr, always24: false), '2 novembre 16:05');
    expect(await shown(fr, always24: true), '2 novembre 16:05');
  });

  testWidgets('every language formats dates; those without Flutter date data '
      'use day-first English', (tester) async {
    addTearDown(tester.platformDispatcher.clearLocalesTestValue);
    for (final language in AppLanguages.all) {
      tester.platformDispatcher.localesTestValue = [language.locale];
      await tester.pumpWidget(
        MaterialApp(
          locale: language.locale,
          supportedLocales: AppLanguages.supportedLocales,
          localizationsDelegates: AppLocalizationDelegates.all,
          home: Builder(
            builder: (context) => Text(
              '${AppFormats.date(context, DateTime(2026, 11, 2))}\n'
              '${AppFormats.longDate(context, DateTime(2026, 11, 2))}\n'
              '${AppFormats.dayAndTime(context, DateTime(2026, 11, 2, 16, 5))}',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull, reason: language.tag);
      if (const {'ha', 'mg', 'so', 'yo', 'ig', 'rw'}.contains(language.tag)) {
        expect(
          find.text('02/11/2026\n2 November 2026\n2 November 16:05'),
          findsOneWidget,
          reason: language.tag,
        );
      }
    }
  });

  for (final language in AppLanguages.all) {
    test(
      '${language.tag} retains names, generic quotas and Google guidance',
      () {
        final l = lookupAppLocalizations(language.locale);
        final generic = l.notice_api_title('device_limit');
        expect(l.notice_deviceLimit_title, generic);
        expect(
          l.notice_controller_title('revoked_identity_device_limit'),
          generic,
        );
        expect(generic, isNot(matches(RegExp(r'[0-9٠-٩۰-۹]'))));
        for (final name in ['Pixel {}', '{} {}', 'Côte d’Ivoire', 'جهاز {}']) {
          expect(
            AppCopy.resolve(l, 'dialog.removeOther', arguments: {'name': name}),
            l.dialog_removeOther(name),
          );
          expect(
            AppCopy.resolve(
              l,
              'locations.chooseCountry',
              arguments: {'name': name},
            ),
            l.locations_chooseCountry(name),
          );
        }
        for (final key in [
          'google.intentMismatch',
          'google.challengeBlocked',
          'google.solveChallenge',
          'google.challengeTitle',
          'google.challengeReady',
          'google.challengeExpired',
          'google.challengeCancelled',
          'google.challengeFailed',
        ]) {
          final text = AppCopy.resolve(l, key);
          expect(text.trim(), isNotEmpty);
          expect(text, isNot(key));
        }
      },
    );
  }

  // Android's VPN covers one profile only, and some of this app's own requests
  // leave outside the tunnel: neither "all apps" nor "always" is true.
  test('the exclusions promise nothing a VPN cannot do', () {
    for (final (tag, promises, profile) in const [
      ('fr', ['toutes les apps', 'toujours'], 'profil professionnel'),
      ('en', ['all apps', 'always'], 'work profile'),
    ]) {
      final l = lookupAppLocalizations(Locale(tag));
      for (final text in [l.splitTunnel_allInVpn, l.splitTunnel_intro]) {
        for (final promise in promises) {
          expect(text.toLowerCase(), isNot(contains(promise)));
        }
      }
      expect(l.splitTunnel_intro, contains(profile));
    }
  });

  test('Filipino diagnostic summaries retain every nonzero event count', () {
    final l = lookupAppLocalizations(const Locale('fil'));
    expect(
      l.diagnostics_eventCount(0),
      'Walang naka-attach na teknikal na event',
    );
    for (final count in [1, 2, 3, 4, 5, 6, 9, 11, 21, 100]) {
      expect(
        AppCopy.resolve(
          l,
          'diagnostics.eventCount',
          arguments: {'count': count},
        ),
        '$count naka-attach na teknikal na event',
      );
    }
  });

  testWidgets(
    'language picker builds a window of flags and a TV remote reaches every choice',
    (tester) async {
      tester.view.physicalSize = const Size(1920, 1080);
      tester.view.devicePixelRatio = 2;
      addTearDown(tester.view.reset);
      Locale? selected;
      await tester.pumpWidget(
        MaterialApp(
          locale: const Locale('fr'),
          supportedLocales: AppLanguages.supportedLocales,
          localizationsDelegates: AppLocalizationDelegates.all,
          builder: (_, child) => TelevisionRemote(child: child!),
          home: Scaffold(
            body: LanguageSettings(
              locale: null,
              onChanged: (locale) => selected = locale,
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      final remote = RemoteReader(tester, []);
      await remote.press(LogicalKeyboardKey.tab);
      await remote.press(LogicalKeyboardKey.enter);

      // Count all mounted children, including the offscreen scroll cache.
      int mountedInSheet(Type type) => find
          .descendant(
            of: find.byType(BottomSheet),
            matching: find.byType(type, skipOffstage: false),
            skipOffstage: false,
          )
          .evaluate()
          .length;
      final initialRows = mountedInSheet(ListTile);
      expect(initialRows, inInclusiveRange(2, 20));
      expect(mountedInSheet(CountryFlag), initialRows - 1);
      final system = find.byKey(const ValueKey('language-system'));
      await remote.pressTo(system, limit: 3);
      expect(tester.widget<ListTile>(system).selected, isTrue);
      for (final language in AppLanguages.sorted) {
        await remote.press(LogicalKeyboardKey.arrowDown);
        final row = find.byKey(ValueKey('language-${language.tag}'));
        expect(focusIsIn(row), isTrue, reason: language.tag);
        expect(focusIsHidden(tester), isFalse, reason: language.tag);
        final flag = find.descendant(
          of: row,
          matching: find.byType(CountryFlag),
        );
        expect(tester.widget<CountryFlag>(flag).countryCode, language.flag);
      }
      expect(mountedInSheet(ListTile), lessThan(AppLanguages.all.length));
      await remote.press(LogicalKeyboardKey.select);
      expect(selected, AppLanguages.sorted.last.locale);
      expect(find.byType(BottomSheet), findsNothing);
      expect(tester.takeException(), isNull);
    },
  );

  for (final language in ['fr', 'ar', 'fa', 'ur']) {
    testWidgets('$language language chevron is mirrored only by Flutter', (
      tester,
    ) async {
      await tester.pumpWidget(
        MaterialApp(
          locale: Locale(language),
          supportedLocales: AppLanguages.supportedLocales,
          localeListResolutionCallback: AppLanguages.resolve,
          localizationsDelegates: AppLocalizationDelegates.all,
          home: Scaffold(
            body: LanguageSettings(locale: Locale(language), onChanged: (_) {}),
          ),
        ),
      );
      await tester.pumpAndSettle();
      final icon = find.byIcon(Icons.chevron_right);
      expect(icon, findsOneWidget);
      expect(find.byIcon(Icons.chevron_left), findsNothing);
      final mirrors = find.descendant(
        of: icon,
        matching: find.byType(Transform),
      );
      if (language == 'fr') {
        expect(mirrors, findsNothing);
      } else {
        expect(tester.widget<Transform>(mirrors).transform.entry(0, 0), -1);
      }
      expect(tester.takeException(), isNull);
    });
  }
}
