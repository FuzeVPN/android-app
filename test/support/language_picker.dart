import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

/// Reveal a choice which may not have been built yet, in the sheet itself.
Future<void> tapLanguage(WidgetTester tester, String tag) async {
  final choice = find.byKey(ValueKey('language-$tag'));
  await tester.scrollUntilVisible(
    choice,
    240,
    scrollable: find.descendant(
      of: find.byType(BottomSheet),
      matching: find.byType(Scrollable),
    ),
  );
  await tester.pumpAndSettle();
  await tester.tap(choice);
  await tester.pumpAndSettle();
}
