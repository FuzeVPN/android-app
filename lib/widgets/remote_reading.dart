import 'dart:math' as math;

import 'package:flutter/foundation.dart' show clampDouble;
import 'package:flutter/widgets.dart';

/// Where the up and down arrows of a TV remote lead.
///
/// Flutter moves the focus from one control to the next and scrolls just
/// enough to show it: a text longer than the screen between the two goes by
/// unseen, and one with no control after it is never reached. Here no press
/// scrolls more than a page. While there is more to read before the next
/// control, the arrow turns a page and the control waits for the next press.
///
/// A control scrolled out of sight loses the focus, so OK cannot press what
/// nobody sees; the arrows then go on from what the page shows.
class RemoteReadingPolicy extends ReadingOrderTraversalPolicy {
  RemoteReadingPolicy({required double keyboardShare})
    : this._(keyboardShare, _Progress());

  RemoteReadingPolicy._(this.keyboardShare, this._progress)
    : super(requestFocusCallback: _progress.requestFocus);

  /// Share of the screen, from the bottom, that a text field leaves to the
  /// keyboard once it has the focus.
  final double keyboardShare;

  /// Kept in sight from one page to the next, before the text is enlarged:
  /// more than a line, so that none is ever cut in two on both pages.
  static const double overlap = 40;

  final _Progress _progress;

  @override
  bool inDirection(FocusNode currentNode, TraversalDirection direction) {
    final FocusScopeNode scope = currentNode.nearestScope!;
    final FocusNode? focused = scope.focusedChild;
    final _Reading? last = _progress.reading;
    _progress.reading = null;
    final _Reading? reading =
        last != null &&
            focused == null &&
            identical(last.scope, scope) &&
            last.area.mounted
        ? last
        : null;
    switch (direction) {
      case TraversalDirection.left:
      case TraversalDirection.right:
        if (reading == null) {
          final bool moved = super.inDirection(currentNode, direction);
          // Flutter shows a control hidden on one side only: beside the last
          // one, it may be above or below what the page shows.
          scope.focusedChild?.context?.findRenderObject()?.showOnScreen();
          return moved;
        }
        final FocusNode? beside = _beside(
          reading.area,
          scope,
          left: direction == TraversalDirection.left,
        );
        if (beside == null) {
          _progress.reading = reading;
          return false;
        }
        requestFocusCallback(beside);
        return true;
      case TraversalDirection.up:
      case TraversalDirection.down:
        return _readOrMove(
          currentNode,
          direction,
          scope: scope,
          focused: focused,
          reading: reading,
        );
    }
  }

  bool _readOrMove(
    FocusNode currentNode,
    TraversalDirection direction, {
    required FocusScopeNode scope,
    required FocusNode? focused,
    required _Reading? reading,
  }) {
    final bool down = direction == TraversalDirection.down;
    ({FocusNode node, VoidCallback focus})? chosen;
    bool moved = false;
    if (reading == null) {
      _progress.choosing = true;
      try {
        moved = super.inDirection(currentNode, direction);
      } finally {
        _progress.choosing = false;
        chosen = _progress.chosen;
        _progress.chosen = null;
      }
      // A scope without any control offers itself.
      if (chosen?.node is FocusScopeNode) chosen = null;
    }
    final FocusNode? below = down || focused == null
        ? null
        : _belowInArea(scope, focused, chosen?.node);
    if (below != null) {
      invalidateScopeData(scope);
      requestFocusCallback(
        below,
        alignmentPolicy: ScrollPositionAlignmentPolicy.keepVisibleAtEnd,
      );
      return true;
    }
    final ScrollableState? area =
        reading?.area ??
        // With no control focused yet, Flutter offers the first or the last one
        // of a page, wherever it is.
        (focused == null && chosen != null && !isInSight(chosen.node)
            ? Scrollable.maybeOf(chosen.node.context!, axis: Axis.vertical)
            : null) ??
        _areaToRead(focused, down: down) ??
        _areaToRead(chosen?.node, down: down) ??
        _areaCrossed(scope, focused, chosen?.node, down: down);
    if (area == null) {
      chosen?.focus();
      return moved;
    }

    final bool leaving = focused != null && _isInside(focused, area);
    // Losing the focus of a text field gives the keyboard's space back to the
    // page: the field may show again, but the reading is past it.
    final double? passed = leaving
        ? _heightIn(area, down ? focused.rect.bottom : focused.rect.top)
        : reading?.direction == direction
        ? reading!.passed
        : null;
    FocusNode? target = chosen?.node;
    if (!leaving &&
        (focused == null || target == null || !_isInside(target, area))) {
      target = _firstFrom(area, scope, down: down, passed: passed);
    }
    final double left = _remaining(area, down: down);
    final double page = _pageOf(area, _rectOf(area).height);
    double distance = left;
    // How far a press may go to focus the target and still show what is
    // between.
    double limit = page;
    bool reached = false;
    if (target != null) {
      if (_isInside(target, area)) {
        final Rect shown = _shownWith(target, area);
        distance = math.min(left, _distanceTo(target, shown, down: down));
        // Above, the keyboard covers what the field leaves below it.
        if (!down) limit = math.min(page, _pageOf(area, shown.height));
        reached = true;
      } else {
        // The keyboard of a field takes part of the area back: its end is read
        // first.
        reached =
            _isBeyond(target.rect, _rectOf(area), down: down) &&
            (distance == 0 || !_isField(target));
      }
    }
    if (distance > limit) {
      distance = math.min(distance, page);
      reached = false;
    }
    if (reached) {
      if (!_isInside(target!, area)) _scroll(area, distance, down: down);
      if (identical(target, chosen?.node)) {
        chosen!.focus();
      } else {
        invalidateScopeData(scope);
        requestFocusCallback(
          target,
          alignmentPolicy: down
              ? ScrollPositionAlignmentPolicy.keepVisibleAtEnd
              : ScrollPositionAlignmentPolicy.keepVisibleAtStart,
        );
      }
      return true;
    }
    invalidateScopeData(scope);
    if (distance > 0) _scroll(area, distance, down: down);
    // The focus stays on a control still in sight on the page being read.
    if (leaving &&
        focused.rect
            .shift(Offset(0, down ? -distance : distance))
            .overlaps(_rectOf(area).deflate(1))) {
      return true;
    }
    focused?.unfocus();
    _progress.reading = (
      scope: scope,
      area: area,
      direction: direction,
      passed: passed,
    );
    return distance > 0;
  }

  /// The closest area around [node] with something left to read.
  static ScrollableState? _areaToRead(FocusNode? node, {required bool down}) {
    final BuildContext? context = node?.context;
    if (context == null) return null;
    ScrollableState? area = Scrollable.maybeOf(context, axis: Axis.vertical);
    while (area != null && _remaining(area, down: down) == 0) {
      area = Scrollable.maybeOf(area.context, axis: Axis.vertical);
    }
    return area;
  }

  /// The first area with something left to read between [from] and [to]: a
  /// text above the buttons of a dialog, or under the bar of a page.
  static ScrollableState? _areaCrossed(
    FocusScopeNode scope,
    FocusNode? from,
    FocusNode? to, {
    required bool down,
  }) {
    ScrollableState? first;
    void visit(Element element) {
      if (element is StatefulElement && element.state is ScrollableState) {
        final ScrollableState area = element.state as ScrollableState;
        if (axisDirectionToAxis(area.axisDirection) == Axis.vertical &&
            Visibility.of(element) &&
            _remaining(area, down: down) > 0) {
          final Rect rect = _rectOf(area);
          if ((from == null || _isBeyond(rect, from.rect, down: down)) &&
              (to == null || _isBeyond(to.rect, rect, down: down)) &&
              (first == null || _isBeyond(_rectOf(first!), rect, down: down))) {
            first = area;
          }
        }
      }
      element.visitChildElements(visit);
    }

    scope.context?.visitChildElements(visit);
    return first;
  }

  /// The control an area above [from] keeps below what it shows, where Flutter
  /// does not look for one above. Null when the area shows one, which is [to].
  static FocusNode? _belowInArea(
    FocusScopeNode scope,
    FocusNode from,
    FocusNode? to,
  ) {
    for (final FocusNode node in scope.traversalDescendants) {
      if (node is FocusScopeNode) continue;
      final ScrollableState? area = Scrollable.maybeOf(
        node.context!,
        axis: Axis.vertical,
      );
      if (area == null) continue;
      final Rect shown = _rectOf(area);
      if (_isBeyond(shown, from.rect, down: false) &&
          _isBeyond(node.rect, shown, down: true) &&
          (to == null || _isBeyond(to.rect, shown, down: false))) {
        return node;
      }
    }
    return null;
  }

  /// The first control of [area] from the edge the reading goes away from and
  /// after what it has [passed], otherwise the first one past the area.
  static FocusNode? _firstFrom(
    ScrollableState area,
    FocusScopeNode scope, {
    required bool down,
    required double? passed,
  }) {
    final Rect shown = _rectOf(area);
    // One taller than the area is ahead until its end has been shown.
    bool endsAhead(FocusNode node) =>
        node.rect.height > shown.height &&
        (down
            ? node.rect.bottom > shown.bottom + 1
            : node.rect.top < shown.top - 1);
    FocusNode? within;
    FocusNode? past;
    bool isFirst(FocusNode node, FocusNode? other) =>
        other == null ||
        (down
            ? node.rect.top < other.rect.top
            : node.rect.bottom > other.rect.bottom);
    for (final FocusNode node in scope.traversalDescendants) {
      if (node is FocusScopeNode) continue;
      if (_isInside(node, area)) {
        final bool ahead = down
            ? (node.rect.top >= shown.top - 1 || endsAhead(node)) &&
                  (passed == null ||
                      _heightIn(area, node.rect.top) >= passed - 1)
            : (node.rect.bottom <= shown.bottom + 1 || endsAhead(node)) &&
                  (passed == null ||
                      _heightIn(area, node.rect.bottom) <= passed + 1);
        if (ahead && isFirst(node, within)) within = node;
      } else if (_isBeyond(node.rect, shown, down: down) &&
          isFirst(node, past)) {
        past = node;
      }
    }
    return within ?? past;
  }

  /// The control beside [area] closest to the middle of what it shows.
  static FocusNode? _beside(
    ScrollableState area,
    FocusScopeNode scope, {
    required bool left,
  }) {
    final Rect shown = _rectOf(area);
    double gap(FocusNode node) => (node.rect.center.dy - shown.center.dy).abs();
    FocusNode? closest;
    for (final FocusNode node in scope.traversalDescendants) {
      if (node is FocusScopeNode || _isInside(node, area)) continue;
      final double middle = node.rect.center.dx;
      if (left ? middle > shown.left : middle < shown.right) continue;
      if (closest == null || gap(node) < gap(closest)) closest = node;
    }
    return closest;
  }

  static bool _isInside(FocusNode node, ScrollableState area) {
    ScrollableState? around = Scrollable.maybeOf(
      node.context!,
      axis: Axis.vertical,
    );
    while (around != null && !identical(around, area)) {
      around = Scrollable.maybeOf(around.context, axis: Axis.vertical);
    }
    return around != null;
  }

  static bool _isField(FocusNode node) =>
      node.context!.findAncestorStateOfType<EditableTextState>() != null;

  static bool _isBeyond(Rect rect, Rect other, {required bool down}) =>
      down ? rect.top >= other.bottom - 1 : rect.bottom <= other.top + 1;

  /// Where the height [y] of the screen falls in what [area] scrolls.
  static double _heightIn(ScrollableState area, double y) {
    final double pixels = area.position.pixels;
    return y -
        _rectOf(area).top +
        (area.axisDirection == AxisDirection.down ? pixels : -pixels);
  }

  /// What [area] shows once [node] has the focus: a text field leaves the
  /// bottom of the screen to the keyboard.
  Rect _shownWith(FocusNode node, ScrollableState area) {
    final Rect shown = _rectOf(area);
    if (!_isField(node)) return shown;
    final double keyboard =
        MediaQuery.sizeOf(area.context).height * (1 - keyboardShare);
    return Rect.fromLTRB(
      shown.left,
      shown.top,
      shown.right,
      // Room for the field itself, however low the area is.
      clampDouble(
        keyboard,
        math.min(shown.top + node.rect.height, shown.bottom),
        shown.bottom,
      ),
    );
  }

  /// How far to scroll to have [node] whole in what is [shown], or the end of
  /// a node taller than that.
  static double _distanceTo(FocusNode node, Rect shown, {required bool down}) =>
      math.max(
        0,
        down ? node.rect.bottom - shown.bottom : shown.top - node.rect.top,
      );

  static double _remaining(ScrollableState area, {required bool down}) {
    final ScrollPosition position = area.position;
    if (!position.hasContentDimensions ||
        !position.hasViewportDimension ||
        !position.physics.allowUserScrolling) {
      return 0;
    }
    final double remaining = _towardsEnd(area, down: down)
        ? position.extentAfter
        : position.extentBefore;
    return remaining < 1 ? 0 : remaining;
  }

  static bool _towardsEnd(ScrollableState area, {required bool down}) =>
      down == (area.axisDirection == AxisDirection.down);

  static double _pageOf(ScrollableState area, double shown) {
    final double kept = MediaQuery.textScalerOf(area.context).scale(overlap);
    return shown - math.min(kept, shown / 2);
  }

  static void _scroll(
    ScrollableState area,
    double distance, {
    required bool down,
  }) {
    if (distance <= 0) return;
    final ScrollPosition position = area.position;
    position.moveTo(
      position.pixels + (_towardsEnd(area, down: down) ? distance : -distance),
      duration: MediaQuery.disableAnimationsOf(area.context)
          ? null
          : const Duration(milliseconds: 100),
      curve: Curves.easeInOut,
    );
  }
}

/// Whether the scrolled areas around [node] show any of it.
bool isInSight(FocusNode node) {
  ScrollableState? area = Scrollable.maybeOf(node.context!);
  while (area != null) {
    if (!node.rect.overlaps(_rectOf(area).deflate(1))) return false;
    area = Scrollable.maybeOf(area.context);
  }
  return true;
}

Rect _rectOf(ScrollableState area) {
  final RenderBox box = area.context.findRenderObject()! as RenderBox;
  return box.localToGlobal(Offset.zero) & box.size;
}

/// What the policy keeps from one press to the next.
class _Progress {
  /// Set while Flutter chooses the next control, which it does not focus yet.
  bool choosing = false;
  ({FocusNode node, VoidCallback focus})? chosen;

  /// The area being read while no control has the focus.
  _Reading? reading;

  void requestFocus(
    FocusNode node, {
    ScrollPositionAlignmentPolicy? alignmentPolicy,
    double? alignment,
    Duration? duration,
    Curve? curve,
  }) {
    void focus() => FocusTraversalPolicy.defaultTraversalRequestFocusCallback(
      node,
      alignmentPolicy: alignmentPolicy,
      alignment: alignment,
      duration: duration,
      curve: curve,
    );
    if (!choosing) return focus();
    chosen = (node: node, focus: focus);
  }
}

/// An area read without any control focused: which way, and the height of its
/// content that way already gone by.
typedef _Reading = ({
  FocusScopeNode scope,
  ScrollableState area,
  TraversalDirection direction,
  double? passed,
});
