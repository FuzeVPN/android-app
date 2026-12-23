import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

/// Drives a page with the arrows of a TV remote, and keeps which lines of a
/// text were shown whole while nothing moved.
class RemoteReader {
  RemoteReader(this.tester, this.texts) {
    look();
  }

  final WidgetTester tester;

  /// The texts to read. They may be built only once scrolled to.
  final List<Finder> texts;

  final Map<int, Set<int>> _read = <int, Set<int>>{};
  final Map<int, int> _lines = <int, int>{};

  /// Notes the lines on screen now.
  void look() {
    for (var index = 0; index < texts.length; index++) {
      final Iterable<Element> found = texts[index].evaluate();
      if (found.isEmpty) continue;
      final Element element = found.single;
      final RenderParagraph paragraph = tester.renderObject<RenderParagraph>(
        find.descendant(
          of: texts[index],
          matching: find.byType(RichText),
          matchRoot: true,
        ),
      );
      final List<Rect> lines = _linesOf(paragraph);
      _lines[index] = lines.length;
      final Rect shown = shownArea(tester, element);
      for (var line = 0; line < lines.length; line++) {
        if (lines[line].top >= shown.top - 0.5 &&
            lines[line].bottom <= shown.bottom + 0.5) {
          _read.putIfAbsent(index, () => <int>{}).add(line);
        }
      }
    }
  }

  Future<void> press(LogicalKeyboardKey key) async {
    await tester.sendKeyEvent(key);
    await tester.pumpAndSettle();
    look();
  }

  /// Presses [arrow] until the focus is inside [target]; the count of presses.
  Future<int> pressTo(
    Finder target, {
    LogicalKeyboardKey arrow = LogicalKeyboardKey.arrowDown,
    int limit = 60,
  }) async {
    for (var presses = 0; presses <= limit; presses++) {
      if (focusIsIn(target)) return presses;
      await press(arrow);
    }
    fail(
      'the remote never reached ${target.describeMatch(Plurality.one)}; focus on '
      '${FocusManager.instance.primaryFocus?.context?.widget}',
    );
  }

  /// What was never shown whole, by text then by line.
  Map<String, List<int>> get unread => <String, List<int>>{
    for (var index = 0; index < texts.length; index++)
      if (_lines[index] == null)
        texts[index].describeMatch(Plurality.one): <int>[-1]
      else if ((_read[index]?.length ?? 0) < _lines[index]!)
        texts[index].describeMatch(Plurality.one): <int>[
          for (var line = 0; line < _lines[index]!; line++)
            if (!(_read[index]?.contains(line) ?? false)) line,
        ],
  };

  static List<Rect> _linesOf(RenderParagraph paragraph) {
    final int length = paragraph.text.toPlainText().length;
    final List<Rect> lines = <Rect>[];
    final Matrix4 toScreen = paragraph.getTransformTo(null);
    for (final TextBox box in paragraph.getBoxesForSelection(
      TextSelection(baseOffset: 0, extentOffset: length),
    )) {
      final Rect rect = MatrixUtils.transformRect(toScreen, box.toRect());
      if (lines.isNotEmpty &&
          (lines.last.center.dy - rect.center.dy).abs() < 4) {
        lines.last = lines.last.expandToInclude(rect);
      } else {
        lines.add(rect);
      }
    }
    return lines;
  }
}

/// The part of the screen where [element] can be seen: the lists around it cut
/// it off.
Rect shownArea(WidgetTester tester, Element element) {
  Rect area =
      Offset.zero & tester.view.physicalSize / tester.view.devicePixelRatio;
  ScrollableState? scrollable = Scrollable.maybeOf(element);
  while (scrollable != null) {
    final RenderBox box = scrollable.context.findRenderObject()! as RenderBox;
    area = area.intersect(box.localToGlobal(Offset.zero) & box.size);
    scrollable = Scrollable.maybeOf(scrollable.context);
  }
  return area;
}

/// The page to read in [screen]: the first area that scrolls down, [except]
/// those inside another finder.
ScrollPosition pageToRead(
  WidgetTester tester,
  Finder screen, {
  Finder? except,
}) => tester
    .stateList<ScrollableState>(
      find.descendant(of: screen, matching: find.byType(Scrollable)),
    )
    .firstWhere(
      (ScrollableState area) =>
          Visibility.of(area.context) &&
          area.axisDirection == AxisDirection.down &&
          area.position.maxScrollExtent > 0 &&
          area.context.findAncestorStateOfType<EditableTextState>() == null &&
          (except == null ||
              find
                  .ancestor(of: find.byWidget(area.widget), matching: except)
                  .evaluate()
                  .isEmpty),
    )
    .position;

/// Presses [arrow] until [page] stops at its end. Each press keeps in sight a
/// part of what was shown before, with or without the space of the keyboard,
/// and never leaves OK on a hidden control.
Future<void> readWithArrow(
  WidgetTester tester,
  ScrollPosition page,
  LogicalKeyboardKey arrow,
) async {
  final bool down = arrow == LogicalKeyboardKey.arrowDown;
  double left() => down ? page.extentAfter : page.extentBefore;
  final List<String> way = <String>[];
  var still = 0;
  for (var press = 0; press < 150 && still < 3; press++) {
    final double top = page.pixels;
    final double bottom = top + page.viewportDimension;
    await tester.sendKeyEvent(arrow);
    await tester.pumpAndSettle();
    way.add('${page.pixels.round()}/${page.viewportDimension.round()}');
    expect(
      down ? bottom - page.pixels : page.pixels + page.viewportDimension - top,
      greaterThanOrEqualTo(39),
      reason: 'a part of the page went by unread: $way',
    );
    expect(focusIsHidden(tester), isFalse, reason: 'OK is out of sight: $way');
    still = left() == 0 ? still + 1 : 0;
  }
  expect(left(), 0, reason: 'the page never ended: $way');
}

/// Whether the focus is on a control that is scrolled away or under another
/// page.
bool focusIsHidden(WidgetTester tester) {
  final FocusNode? focus = FocusManager.instance.primaryFocus;
  final BuildContext? context = focus?.context;
  if (focus == null || focus is FocusScopeNode || context == null) return false;
  return ModalRoute.of(context)?.isCurrent == false ||
      !focus.rect.overlaps(shownArea(tester, context as Element));
}

/// Whether the primary focus is [target] or inside it.
bool focusIsIn(Finder target) {
  final BuildContext? focused = FocusManager.instance.primaryFocus?.context;
  return focused != null &&
      find
          .ancestor(
            of: find.byElementPredicate((Element e) => e == focused),
            matching: target,
            matchRoot: true,
          )
          .evaluate()
          .isNotEmpty;
}
