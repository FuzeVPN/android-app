import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/app_theme.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/app_localization_delegates.dart';
import 'package:fuzevpn_android/widgets/notice_card.dart';

void main() {
  for (final ThemeData theme in <ThemeData>[
    FuzeVpnTheme.light(),
    FuzeVpnTheme.dark(),
  ]) {
    final ColorScheme scheme = theme.colorScheme;
    for (final (AppNoticeKind kind, IconData icon, Color background)
        in <(AppNoticeKind, IconData, Color)>[
          (
            AppNoticeKind.success,
            Icons.check_circle_outline,
            scheme.secondaryContainer,
          ),
          (
            AppNoticeKind.information,
            Icons.info_outline,
            scheme.surfaceContainerHigh,
          ),
          (AppNoticeKind.error, Icons.error_outline, scheme.errorContainer),
        ]) {
      testWidgets('the card shows the kind the notice gives, whatever its text '
          '(${kind.name}, ${theme.brightness.name})', (tester) async {
        var dismissed = 0;
        await tester.pumpWidget(
          MaterialApp(
            locale: const Locale('fr'),
            supportedLocales: AppLanguages.supportedLocales,
            localizationsDelegates: AppLocalizationDelegates.all,
            theme: theme,
            home: Scaffold(
              body: NoticeCard(
                notice: AppNotice(
                  titleKey: 'connection.protocol',
                  messageKey: 'connection.amneziaRemoved',
                  kind: kind,
                ),
                onDismiss: () => dismissed++,
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(find.byIcon(icon), findsOneWidget);
        for (final IconData other in <IconData>[
          Icons.check_circle_outline,
          Icons.info_outline,
          Icons.error_outline,
        ]) {
          if (other != icon) expect(find.byIcon(other), findsNothing);
        }
        expect(tester.widget<Card>(find.byType(Card)).color, background);
        final double back = background.computeLuminance();
        for (final Text text in tester.widgetList<Text>(find.byType(Text))) {
          final double front = text.style!.color!.computeLuminance();
          expect(
            (math.max(front, back) + 0.05) / (math.min(front, back) + 0.05),
            greaterThanOrEqualTo(4.5),
            reason: text.data,
          );
        }
        await tester.tap(find.byTooltip('Fermer le message'));
        expect(dismissed, 1);
        expect(tester.takeException(), isNull);
      });
    }
  }

  test('a notice is a failure unless its author says otherwise', () {
    expect(
      const AppNotice(titleKey: 'title', messageKey: 'message').kind,
      AppNoticeKind.error,
    );
  });
}
