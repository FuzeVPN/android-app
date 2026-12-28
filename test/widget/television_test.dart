import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/billing_controller.dart';
import 'package:fuzevpn_android/core/device_profile.dart';
import 'package:fuzevpn_android/core/play_billing.dart';
import 'package:fuzevpn_android/widgets/external_link.dart';
import 'package:fuzevpn_android/widgets/main_action_focus.dart';
import 'package:fuzevpn_android/widgets/remote_focus.dart';
import 'package:fuzevpn_android/widgets/television_remote.dart';
import 'package:qr/qr.dart';

import '../support/television_reading.dart';

const _device = MethodChannel('com.fuzevpn/device');
final _ring = find.byKey(const ValueKey('remote-focus-ring'));

/// A touch, as on a phone: focus rings disappear until the next key.
Future<void> _touch(WidgetTester tester) async {
  final TestGesture gesture = await tester.startGesture(
    Offset.zero,
    kind: PointerDeviceKind.touch,
  );
  await gesture.cancel();
  await tester.pump();
}

/// The key of the button that holds the primary focus.
Key? _focusedKey() => FocusManager.instance.primaryFocus?.context
    ?.findAncestorWidgetOfExactType<TextButton>()
    ?.key;

Widget _buttons() => MaterialApp(
  builder: (BuildContext context, Widget? child) =>
      RemoteFocusHighlight(child: child!),
  home: Scaffold(
    body: Center(
      child: Column(
        mainAxisSize: MainAxisSize.min,
        children: <Widget>[
          TextButton(
            key: const ValueKey('first'),
            onPressed: () {},
            child: const Text('Premier'),
          ),
          TextButton(
            key: const ValueKey('second'),
            onPressed: () {},
            child: const Text('Second'),
          ),
        ],
      ),
    ),
  ),
);

void main() {
  group('anneau de focus', () {
    testWidgets('suit la télécommande et disparaît au toucher', (tester) async {
      await tester.pumpWidget(_buttons());
      await _touch(tester);
      expect(_ring, findsNothing);

      // Without a focused control, the first arrow press focuses one.
      await tester.sendKeyEvent(LogicalKeyboardKey.arrowDown);
      await tester.pump();
      await tester.pump();
      expect(_ring, findsOneWidget);
      expect(_focusedKey(), const ValueKey('first'));

      await tester.sendKeyEvent(LogicalKeyboardKey.arrowDown);
      await tester.pump();
      await tester.pump();
      expect(_focusedKey(), const ValueKey('second'));
      expect(_ring, findsOneWidget);

      await _touch(tester);
      await tester.pump();
      expect(_ring, findsNothing);
    });

    testWidgets('rien autour d’un champ de saisie', (tester) async {
      await tester.pumpWidget(
        MaterialApp(
          builder: (BuildContext context, Widget? child) =>
              RemoteFocusHighlight(child: child!),
          home: const Scaffold(body: TextField(autofocus: true)),
        ),
      );
      await tester.sendKeyEvent(LogicalKeyboardKey.shiftLeft);
      await tester.pump();
      await tester.pump();
      expect(
        FocusManager.instance.highlightMode,
        FocusHighlightMode.traditional,
      );
      expect(_ring, findsNothing);
      await _touch(tester);
    });
  });

  group('télécommande TV', () {
    Widget form() => MaterialApp(
      builder: (BuildContext context, Widget? child) =>
          RemoteFocusHighlight(child: TelevisionRemote(child: child!)),
      home: Scaffold(
        body: Column(
          children: <Widget>[
            TextButton(
              key: const ValueKey('first'),
              autofocus: true,
              onPressed: () {},
              child: const Text('Premier'),
            ),
            const TextField(key: ValueKey('email')),
            const TextField(key: ValueKey('password')),
            TextButton(
              key: const ValueKey('submit'),
              onPressed: () {},
              child: const Text('Valider'),
            ),
          ],
        ),
      ),
    );

    bool hasFocus(String key) =>
        FocusManager.instance.primaryFocus?.context
            ?.findAncestorWidgetOfExactType<TextField>()
            ?.key ==
        ValueKey(key);

    // What the page loses at the bottom: the Scaffold shrinks its body.
    double keyboardSpace(WidgetTester tester) =>
        600 - tester.getSize(find.byType(Column)).height;

    testWidgets('le focus se voit dès l’ouverture, sans touche', (
      tester,
    ) async {
      await tester.pumpWidget(form());
      await tester.pump();
      await tester.pump();
      expect(
        FocusManager.instance.highlightMode,
        FocusHighlightMode.traditional,
      );
      expect(_focusedKey(), const ValueKey('first'));
      expect(_ring, findsOneWidget);
      expect(keyboardSpace(tester), 0);
    });

    testWidgets('haut et bas sortent des champs, OK rouvre le clavier', (
      tester,
    ) async {
      await tester.pumpWidget(form());
      await tester.pump();
      Future<void> press(LogicalKeyboardKey key) async {
        await tester.sendKeyEvent(key);
        await tester.pump();
        await tester.pump();
      }

      await press(LogicalKeyboardKey.arrowDown);
      expect(hasFocus('email'), isTrue);
      // The lower half stays free for the TV keyboard.
      expect(keyboardSpace(tester), 300);

      await press(LogicalKeyboardKey.arrowDown);
      expect(hasFocus('password'), isTrue);

      // The keyboard closed with Back: OK brings it back.
      tester.testTextInput.log.clear();
      await press(LogicalKeyboardKey.select);
      expect(
        tester.testTextInput.log.map((MethodCall call) => call.method),
        contains('TextInput.show'),
      );
      expect(hasFocus('password'), isTrue);

      await press(LogicalKeyboardKey.arrowDown);
      expect(_focusedKey(), const ValueKey('submit'));
      expect(keyboardSpace(tester), 0);

      await press(LogicalKeyboardKey.arrowUp);
      expect(hasFocus('password'), isTrue);
      await press(LogicalKeyboardKey.arrowUp);
      await press(LogicalKeyboardKey.arrowUp);
      expect(_focusedKey(), const ValueKey('first'));
    });

    // The page behind keeps its controls: an arrow then went to them, and OK
    // pressed what the page in front hides.
    testWidgets('fermer le clavier garde la télécommande sur la page', (
      tester,
    ) async {
      await tester.pumpWidget(form());
      await tester.pump();
      tester
          .state<NavigatorState>(find.byType(Navigator))
          .push(
            MaterialPageRoute<void>(
              builder: (_) => Scaffold(
                body: Column(
                  children: <Widget>[
                    const TextField(key: ValueKey('search')),
                    TextButton(
                      key: const ValueKey('front'),
                      onPressed: () {},
                      child: const Text('Devant'),
                    ),
                  ],
                ),
              ),
            ),
          );
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('search')));
      await tester.pumpAndSettle();
      expect(hasFocus('search'), isTrue);
      closeKeyboard();
      await tester.pumpAndSettle();
      expect(hasFocus('search'), isFalse);
      expect(keyboardSpace(tester), 0);

      await tester.sendKeyEvent(LogicalKeyboardKey.arrowDown);
      await tester.pumpAndSettle();
      expect(hasFocus('search'), isTrue);
      await tester.sendKeyEvent(LogicalKeyboardKey.arrowDown);
      await tester.pumpAndSettle();
      expect(_focusedKey(), const ValueKey('front'));
      // The button pressed keeps the focus.
      closeKeyboard();
      await tester.pumpAndSettle();
      expect(_focusedKey(), const ValueKey('front'));
    });

    testWidgets('rend le réglage du focus en partant', (tester) async {
      final FocusHighlightStrategy before =
          FocusManager.instance.highlightStrategy;
      await tester.pumpWidget(form());
      expect(
        FocusManager.instance.highlightStrategy,
        FocusHighlightStrategy.alwaysTraditional,
      );
      await tester.pumpWidget(const SizedBox());
      expect(FocusManager.instance.highlightStrategy, before);
    });
  });

  group('lecture à la télécommande', () {
    // The buttons say how often they were pressed, by key.
    final Map<String, int> pressed = <String, int>{};
    setUp(pressed.clear);

    Widget button(String key) => TextButton(
      key: ValueKey<String>(key),
      onPressed: () => pressed[key] = (pressed[key] ?? 0) + 1,
      child: Text(key),
    );

    Widget text(String key, int words) => Text(
      List<String>.generate(words, (int word) => 'mot$word').join(' '),
      key: ValueKey<String>(key),
    );

    Finder keyed(String key) => find.byKey(ValueKey<String>(key));

    Future<void> show(
      WidgetTester tester,
      Widget home, {
      double scale = 2,
    }) async {
      tester.view.physicalSize = const Size(1728, 972);
      tester.view.devicePixelRatio = 2;
      addTearDown(tester.view.reset);
      await tester.pumpWidget(
        MaterialApp(
          builder: (BuildContext context, Widget? child) => MediaQuery(
            data: MediaQuery.of(
              context,
            ).copyWith(textScaler: TextScaler.linear(scale)),
            child: RemoteFocusHighlight(child: TelevisionRemote(child: child!)),
          ),
          home: home,
        ),
      );
      await tester.pumpAndSettle();
    }

    // A rail beside a list that only builds what it shows, as the home pages
    // on a TV. The texts are longer than what the list keeps built.
    Widget page() => Scaffold(
      body: Row(
        children: <Widget>[
          SizedBox(
            width: 120,
            child: Column(children: <Widget>[button('rail')]),
          ),
          Expanded(
            child: ListView(
              children: <Widget>[
                button('premier'),
                text('milieu-1', 120),
                text('milieu-2', 120),
                button('second'),
                text('fin-1', 120),
                text('fin-2', 120),
              ],
            ),
          ),
        ],
      ),
    );

    final List<Finder> texts = <Finder>[
      for (final String key in <String>[
        'milieu-1',
        'milieu-2',
        'fin-1',
        'fin-2',
      ])
        keyed(key),
    ];

    for (final double scale in <double>[1, 2]) {
      testWidgets('une page se lit en entier, dans les deux sens ($scale)', (
        tester,
      ) async {
        await show(tester, page(), scale: scale);
        final RemoteReader down = RemoteReader(tester, texts);
        await down.pressTo(
          keyed('premier'),
          arrow: LogicalKeyboardKey.arrowRight,
        );
        await down.pressTo(keyed('second'));
        for (var press = 0; press < 40; press++) {
          await down.press(LogicalKeyboardKey.arrowDown);
        }
        expect(down.unread, isEmpty);
        final ScrollPosition list = tester
            .state<ScrollableState>(find.byType(Scrollable).first)
            .position;
        expect(list.extentAfter, 0);

        final RemoteReader up = RemoteReader(tester, texts);
        await up.pressTo(keyed('second'), arrow: LogicalKeyboardKey.arrowUp);
        await up.pressTo(keyed('premier'), arrow: LogicalKeyboardKey.arrowUp);
        await up.press(LogicalKeyboardKey.arrowUp);
        expect(up.unread, isEmpty);
        expect(list.extentBefore, 0);
        expect(pressed, isEmpty);
        expect(tester.takeException(), isNull);
      });
    }

    testWidgets('OK n’actionne pas un bouton sorti de l’écran, la barre '
        'latérale reste à portée', (tester) async {
      await show(tester, page());
      final RemoteReader reader = RemoteReader(tester, texts);
      await reader.pressTo(
        keyed('premier'),
        arrow: LogicalKeyboardKey.arrowRight,
      );
      await reader.press(LogicalKeyboardKey.arrowDown);
      await reader.press(LogicalKeyboardKey.arrowDown);
      // Reading between the two buttons: neither is on screen.
      expect(keyed('second').hitTestable(), findsNothing);
      expect(keyed('premier').hitTestable(), findsNothing);
      await reader.press(LogicalKeyboardKey.select);
      expect(pressed, isEmpty);
      expect(_ring, findsNothing);
      await reader.press(LogicalKeyboardKey.arrowLeft);
      expect(focusIsIn(keyed('rail')), isTrue);
      expect(_ring, findsOneWidget);
      expect(tester.takeException(), isNull);
    });

    // As a page or a tab does when it opens, wherever it was left.
    for (final (String place, double offset) in <(String, double)>[
      ('en haut', 0),
      ('au milieu', 500),
      ('en bas', double.infinity),
    ]) {
      for (final LogicalKeyboardKey arrow in <LogicalKeyboardKey>[
        LogicalKeyboardKey.arrowDown,
        LogicalKeyboardKey.arrowUp,
      ]) {
        testWidgets('la première flèche part de ce que montre la page, $place '
            '(${arrow.keyLabel})', (tester) async {
          await show(
            tester,
            Scaffold(
              body: SingleChildScrollView(
                child: Column(
                  children: <Widget>[
                    for (var index = 0; index < 6; index++) ...<Widget>[
                      button('bouton-$index'),
                      text('texte-$index', 25),
                    ],
                  ],
                ),
              ),
            ),
          );
          final ScrollPosition page = tester
              .state<ScrollableState>(find.byType(Scrollable))
              .position;
          page.jumpTo(math.min(offset, page.maxScrollExtent));
          await tester.pumpAndSettle();
          final double before = page.pixels;
          await tester.sendKeyEvent(arrow);
          await tester.pumpAndSettle();
          expect(focusIsHidden(tester), isFalse);
          expect(
            (page.pixels - before).abs(),
            lessThan(page.viewportDimension),
          );
          await tester.sendKeyEvent(LogicalKeyboardKey.select);
          await tester.pumpAndSettle();
          for (final String key in pressed.keys) {
            expect(keyed(key).hitTestable(), findsOneWidget);
          }
          expect(tester.takeException(), isNull);
        });
      }
    }

    testWidgets('un bouton qui se désactive garde le focus : OK n’actionne pas '
        'le bouton d’avant', (tester) async {
      final ValueNotifier<bool> busy = ValueNotifier<bool>(false);
      addTearDown(busy.dispose);
      await show(
        tester,
        scale: 1,
        Scaffold(
          body: Column(
            children: <Widget>[
              button('premier'),
              ValueListenableBuilder<bool>(
                valueListenable: busy,
                builder: (_, bool value, _) => TextButton(
                  key: const ValueKey<String>('second'),
                  onPressed: value ? null : () => busy.value = true,
                  child: const Text('second'),
                ),
              ),
            ],
          ),
        ),
      );
      final RemoteReader remote = RemoteReader(tester, const <Finder>[]);
      await remote.pressTo(keyed('premier'), limit: 1);
      await remote.pressTo(keyed('second'), limit: 1);
      for (var press = 0; press < 2; press++) {
        await remote.press(LogicalKeyboardKey.select);
        expect(busy.value, isTrue);
        expect(focusIsIn(keyed('second')), isTrue);
      }
      expect(pressed, isEmpty);
      busy.value = false;
      await tester.pumpAndSettle();
      expect(focusIsIn(keyed('second')), isTrue);
      expect(tester.takeException(), isNull);
    });

    testWidgets('un bouton qu’un message pousse sous l’écran perd le focus', (
      tester,
    ) async {
      final ValueNotifier<int> tries = ValueNotifier<int>(0);
      addTearDown(tries.dispose);
      await show(
        tester,
        scale: 1,
        Scaffold(
          body: SingleChildScrollView(
            child: ValueListenableBuilder<int>(
              valueListenable: tries,
              builder: (_, int value, _) => Column(
                children: <Widget>[
                  if (value > 0) const SizedBox(height: 90),
                  const SizedBox(height: 430),
                  TextButton(
                    key: const ValueKey<String>('restaurer'),
                    onPressed: () => tries.value++,
                    child: const Text('restaurer'),
                  ),
                ],
              ),
            ),
          ),
        ),
      );
      final RemoteReader remote = RemoteReader(tester, const <Finder>[]);
      await remote.pressTo(keyed('restaurer'), limit: 1);
      await remote.press(LogicalKeyboardKey.select);
      expect(tries.value, 1);
      expect(keyed('restaurer').hitTestable(), findsNothing);
      expect(focusIsHidden(tester), isFalse);
      await remote.press(LogicalKeyboardKey.select);
      expect(tries.value, 1);
      // The next arrow shows it again.
      await remote.pressTo(keyed('restaurer'), limit: 1);
      expect(keyed('restaurer').hitTestable(), findsOneWidget);
      expect(tester.takeException(), isNull);
    });

    testWidgets('un bouton qui disparaît ne rend pas le focus à un bouton '
        'sorti de l’écran', (tester) async {
      final ValueNotifier<bool> busy = ValueNotifier<bool>(false);
      addTearDown(busy.dispose);
      await show(
        tester,
        scale: 1,
        Scaffold(
          body: SingleChildScrollView(
            child: Column(
              children: <Widget>[
                button('premier'),
                const SizedBox(height: 460),
                ValueListenableBuilder<bool>(
                  valueListenable: busy,
                  builder: (_, bool value, _) => value
                      ? const SizedBox(key: ValueKey<String>('second'))
                      : TextButton(
                          key: const ValueKey<String>('second'),
                          onPressed: () => busy.value = true,
                          child: const Text('second'),
                        ),
                ),
                const SizedBox(height: 460),
              ],
            ),
          ),
        ),
      );
      final RemoteReader remote = RemoteReader(tester, const <Finder>[]);
      await remote.pressTo(keyed('premier'), limit: 1);
      await remote.pressTo(keyed('second'), limit: 2);
      expect(keyed('premier').hitTestable(), findsNothing);
      await remote.press(LogicalKeyboardKey.select);
      expect(busy.value, isTrue);
      expect(focusIsHidden(tester), isFalse);
      await remote.press(LogicalKeyboardKey.select);
      expect(pressed, isEmpty);
      // The page stays where it was, and the arrows go on.
      busy.value = false;
      await tester.pumpAndSettle();
      expect(keyed('second').hitTestable(), findsOneWidget);
      await remote.pressTo(keyed('second'), limit: 1);
      expect(tester.takeException(), isNull);
    });

    for (final (LogicalKeyboardKey arrow, bool below)
        in <(LogicalKeyboardKey, bool)>[
          (LogicalKeyboardKey.arrowLeft, true),
          (LogicalKeyboardKey.arrowRight, false),
        ]) {
      testWidgets('un bouton atteint de côté se montre, même '
          '${below ? 'sous' : 'au-dessus de'} l’écran', (tester) async {
        final List<Widget> children = <Widget>[
          Align(alignment: Alignment.topRight, child: button('droite')),
          text('entre', 70),
          Align(alignment: Alignment.topLeft, child: button('gauche')),
        ];
        await show(tester, Scaffold(body: ListView(children: children)));
        final (String from, String to) = below
            ? ('droite', 'gauche')
            : ('gauche', 'droite');
        final RemoteReader reader = RemoteReader(tester, const <Finder>[]);
        if (!below) await reader.pressTo(keyed(from));
        Focus.of(
          tester.element(
            find.descendant(of: keyed(from), matching: find.byType(Text)),
          ),
        ).requestFocus();
        await tester.pumpAndSettle();
        expect(keyed(to).hitTestable(), findsNothing);
        await reader.press(arrow);
        expect(focusIsHidden(tester), isFalse);
        expect(focusIsIn(keyed(to)), isTrue);
        expect(keyed(to).hitTestable(), findsOneWidget);
        expect(tester.takeException(), isNull);
      });
    }

    testWidgets('un dialogue sans autre bouton que ses actions se lit avant '
        'elles, puis se relit', (tester) async {
      await show(
        tester,
        Scaffold(
          body: Builder(
            builder: (BuildContext context) => TextButton(
              key: const ValueKey<String>('open'),
              autofocus: true,
              onPressed: () => showDialog<void>(
                context: context,
                builder: (_) => AlertDialog(
                  scrollable: true,
                  title: const Text('Titre'),
                  content: text('dialogue', 150),
                  actions: <Widget>[button('annuler'), button('valider')],
                ),
              ),
              child: const Text('open'),
            ),
          ),
        ),
      );
      await tester.sendKeyEvent(LogicalKeyboardKey.select);
      await tester.pumpAndSettle();
      final RemoteReader down = RemoteReader(tester, <Finder>[
        keyed('dialogue'),
      ]);
      await down.pressTo(keyed('annuler'));
      expect(down.unread, isEmpty);
      final RemoteReader up = RemoteReader(tester, <Finder>[keyed('dialogue')]);
      for (var press = 0; press < 30; press++) {
        await up.press(LogicalKeyboardKey.arrowUp);
      }
      expect(up.unread, isEmpty);
      // The actions come back within reach.
      await up.pressTo(keyed('annuler'));
      await up.press(LogicalKeyboardKey.arrowRight);
      await up.press(LogicalKeyboardKey.select);
      expect(pressed, <String, int>{'valider': 1});
      expect(tester.takeException(), isNull);
    });

    // The main action of a page, built by a list, above or below a long text.
    Widget mainAction(ValueNotifier<String> action, {bool below = false}) {
      final List<Widget> children = <Widget>[
        ValueListenableBuilder<String>(
          valueListenable: action,
          builder: (BuildContext context, String name, _) => MainActionFocus(
            action: name,
            builder: (BuildContext context, FocusNode? focus) {
              final Widget button = FilledButton(
                key: const ValueKey<String>('action'),
                focusNode: focus,
                onPressed: name == 'attendre'
                    ? null
                    : () => pressed[name] = (pressed[name] ?? 0) + 1,
                child: Text(name),
              );
              // As the stop of a VPN, which comes with an explanation.
              return name == 'arrêter'
                  ? Column(children: <Widget>[button, const Text('note')])
                  : button;
            },
          ),
        ),
        text('texte-1', 120),
        text('texte-2', 120),
      ];
      return DeviceProfileScope(
        profile: const DeviceProfile(television: true),
        child: Scaffold(
          body: ListView(
            children: below ? children.reversed.toList() : children,
          ),
        ),
      );
    }

    testWidgets('l’action principale a le focus d’emblée et à chaque '
        'changement', (tester) async {
      final ValueNotifier<String> action = ValueNotifier<String>('connecter');
      addTearDown(action.dispose);
      await show(tester, mainAction(action));
      expect(focusIsIn(keyed('action')), isTrue);
      expect(_ring, findsOneWidget);
      for (final String name in <String>['arrêter', 'attendre', 'connecter']) {
        action.value = name;
        await tester.pumpAndSettle();
        expect(focusIsIn(keyed('action')), isTrue);
        if (name == 'attendre') {
          await tester.sendKeyEvent(LogicalKeyboardKey.select);
          expect(pressed, isEmpty);
        }
      }
      await tester.sendKeyEvent(LogicalKeyboardKey.select);
      expect(pressed, <String, int>{'connecter': 1});
    });

    testWidgets('l’action principale hors de l’écran ne prend pas le focus', (
      tester,
    ) async {
      final ValueNotifier<String> action = ValueNotifier<String>('connecter');
      addTearDown(action.dispose);
      await show(tester, mainAction(action));
      final RemoteReader reader = RemoteReader(tester, const <Finder>[]);
      for (var press = 0; press < 30; press++) {
        await reader.press(LogicalKeyboardKey.arrowDown);
      }
      final Finder built = find.byKey(
        const ValueKey<String>('action'),
        skipOffstage: false,
      );
      expect(built, findsNothing);
      // On the way back, the list builds the button again before it shows.
      tester
          .state<ScrollableState>(find.byType(Scrollable).first)
          .position
          .jumpTo(150);
      await tester.pumpAndSettle();
      expect(built, findsOneWidget);
      expect(keyed('action').hitTestable(), findsNothing);
      expect(focusIsHidden(tester), isFalse);
      action.value = 'arrêter';
      await tester.pumpAndSettle();
      expect(focusIsHidden(tester), isFalse);
      await reader.press(LogicalKeyboardKey.select);
      expect(pressed, isEmpty);
      await reader.pressTo(keyed('action'), arrow: LogicalKeyboardKey.arrowUp);
      await reader.press(LogicalKeyboardKey.select);
      expect(pressed, <String, int>{'arrêter': 1});
    });

    testWidgets('l’action principale sous une autre page attend sa '
        'fermeture', (tester) async {
      final ValueNotifier<String> action = ValueNotifier<String>('attendre');
      addTearDown(action.dispose);
      await show(tester, mainAction(action));
      final NavigatorState navigator = tester.state<NavigatorState>(
        find.byType(Navigator),
      );
      unawaited(
        navigator.push<void>(
          MaterialPageRoute<void>(
            builder: (_) => Scaffold(body: Center(child: button('par-dessus'))),
          ),
        ),
      );
      await tester.pumpAndSettle();
      final RemoteReader reader = RemoteReader(tester, const <Finder>[]);
      await reader.pressTo(keyed('par-dessus'));
      action.value = 'arrêter';
      await tester.pumpAndSettle();
      expect(focusIsIn(keyed('par-dessus')), isTrue);
      await reader.press(LogicalKeyboardKey.select);
      expect(pressed, <String, int>{'par-dessus': 1});
      navigator.pop();
      await tester.pumpAndSettle();
      expect(focusIsIn(keyed('action')), isTrue);
    });

    for (final int words in <int>[80, 120, 160]) {
      testWidgets('un texte de $words mots avant un champ se lit avant que le '
          'clavier prenne sa place, dans les deux sens', (tester) async {
        await show(
          tester,
          Scaffold(
            body: ListView(
              children: <Widget>[
                button('premier'),
                text('avant', words),
                const TextField(key: ValueKey<String>('champ')),
                text('après', words),
                button('dernier'),
              ],
            ),
          ),
        );
        final RemoteReader down = RemoteReader(tester, <Finder>[
          keyed('avant'),
          keyed('après'),
        ]);
        await down.pressTo(keyed('champ'));
        await down.pressTo(keyed('dernier'));
        expect(down.unread, isEmpty);
        final RemoteReader up = RemoteReader(tester, <Finder>[
          keyed('avant'),
          keyed('après'),
        ]);
        await up.pressTo(keyed('champ'), arrow: LogicalKeyboardKey.arrowUp);
        await up.pressTo(keyed('premier'), arrow: LogicalKeyboardKey.arrowUp);
        expect(up.unread, isEmpty);
        expect(tester.takeException(), isNull);
      });
    }
  });

  group('profil de l’appareil', () {
    tearDown(
      () => TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(_device, null),
    );

    void answer(Object? Function(MethodCall call) reply) =>
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
            .setMockMethodCallHandler(_device, (call) async => reply(call));

    testWidgets('lit une TV Amazon', (tester) async {
      MethodCall? received;
      answer((call) {
        received = call;
        return <String, Object>{'television': true, 'amazon': true};
      });
      expect(
        await DeviceProfile.load(),
        const DeviceProfile(television: true, amazon: true),
      );
      expect(received?.method, 'getProfile');
      expect(received?.arguments, isNull);
    });

    testWidgets('identifie Play seulement sur déclaration explicite', (
      tester,
    ) async {
      for (final source in <Object?>[true, false, 'true', null]) {
        answer(
          (_) => <String, Object?>{
            'television': false,
            'amazon': false,
            'play_install': source,
          },
        );
        expect((await DeviceProfile.load()).playInstall, source == true);
      }
    });

    testWidgets('garde le téléphone sans réponse valable', (tester) async {
      answer((_) => <String, Object>{'television': 'yes', 'amazon': false});
      expect(await DeviceProfile.load(), DeviceProfile.handheld);
      answer((_) => throw PlatformException(code: 'unavailable'));
      expect(await DeviceProfile.load(), DeviceProfile.handheld);
    });
  });

  testWidgets('le QR code tient dans sa place, modules entiers', (
    tester,
  ) async {
    final Uri url = Uri.parse(
      'https://play.google.com/store/account/subscriptions?sku=premium&package=com.fuzevpn',
    );
    await tester.pumpWidget(Center(child: LinkQrCode(url: url)));
    final Finder code = find.byKey(const ValueKey('external-link-qr'));
    expect(tester.getSize(code), const Size.square(168));
    // The same address, encoded as the dialog does, fits with its quiet zone.
    final QrImage image = QrImage(
      QrCode(
        payload: QrPayload.fromString(url.toString()),
        errorCorrectLevel: QrErrorCorrectLevel.medium,
      ),
    );
    expect((168 / (image.moduleCount + 8)).floor(), greaterThanOrEqualTo(3));
  });

  test('Fire TV : aucune offre, le compte abonné se connecte', () async {
    final BillingController billing = BillingController(
      gateway: const UnavailablePlayBillingGateway.otherStore(),
      api: const UnavailableBillingApi(),
      currentAccount: () => null,
    );
    addTearDown(billing.dispose);
    await billing.loadPlans();
    expect(billing.plans, isEmpty);
    expect(billing.messageKey, 'billing.otherStore');
  });
}
