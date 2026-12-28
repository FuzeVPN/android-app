import 'dart:math' as math;

import 'package:flutter/foundation.dart' show clampDouble;
import 'package:flutter/gestures.dart'
    show HitTestEntry, HitTestResult, HitTestTarget;
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart' show KeyDownEvent, KeyEvent;

import '../app_controller.dart' show AppNotice;
import '../core/device_profile.dart';
import 'notice_card.dart';

/// Keeps what a page has to tell in sight, above the page that scrolls: what
/// became of an action is read where the user acts, however far down the
/// button is.
///
/// Nothing is covered. The page gives the messages the room they take, and
/// what it shows stays in place on the screen, so that the control just used
/// and those after it do not move.
class PageMessages extends StatefulWidget {
  const PageMessages({
    super.key,
    this.notice,
    this.onNoticeDismissed,
    this.others = const <Widget>[],
    this.reminders = const <Widget>[],
    this.action,
    required this.child,
    this.margin = 24,
    this.maxWidth = double.infinity,
  }) : assert(notice == null || onNoticeDismissed != null),
       assert(action == null || reminders.length > 0);

  final AppNotice? notice;
  final VoidCallback? onNoticeDismissed;

  /// What else the page has to tell now, in a few words: shown first. Two of
  /// the same type are told apart by a key.
  final List<Widget> others;

  /// What waits for the user below that, as long as nothing is done about it.
  final List<Widget> reminders;

  /// The button that does it, in sight under the messages however long they
  /// are. A remote, which reads on its way, comes to it at their end.
  final Widget? action;

  /// The page, which scrolls by itself.
  final Widget child;

  /// On both sides, and the width of the page between them: they line the
  /// messages up with it.
  final double margin;
  final double maxWidth;

  /// Of the height available, at most: the rest is the page's. Longer messages
  /// scroll, their beginning shown first. A field being filled in may leave
  /// them less, or nothing until the keyboard closes.
  static const double share = 0.5;

  /// The same with an [action], unless the page is low: under this height, in
  /// text that is not enlarged, it has no room for both.
  static const double shareWithAction = 0.6;
  static const double lowPage = 240;

  bool get _tells =>
      notice != null || others.isNotEmpty || reminders.isNotEmpty;

  /// What tells each message from the others, in the order they are shown.
  List<Object> get _told => <Object>[
    for (final Widget message in others) message.key ?? message.runtimeType,
    ?notice,
    for (final Widget message in reminders) message.key ?? message.runtimeType,
  ];

  @override
  State<PageMessages> createState() => _PageMessagesState();
}

class _PageMessagesState extends State<PageMessages> {
  final _MessageRoom _room = _MessageRoom();
  final ScrollController _messages = ScrollController();
  final GlobalKey _list = GlobalKey();
  final FocusNode _within = FocusNode(
    debugLabel: 'page-messages',
    canRequestFocus: false,
    skipTraversal: true,
  );
  late ScrollBehavior _behavior;

  /// How far down the page the place last touched, or the control OK was last
  /// pressed on, begins. Forgotten once the page scrolls.
  double? _used;

  /// The [PageMainAction] of the page, if it has one.
  BuildContext? _main;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final ScrollBehavior behavior = ScrollConfiguration.of(context);
    _behavior = behavior.copyWith(
      physics: _KeepInPlace(_room, parent: behavior.getScrollPhysics(context)),
    );
  }

  @override
  void didUpdateWidget(PageMessages oldWidget) {
    super.didUpdateWidget(oldWidget);
    _room.above = _roomAbove();
    WidgetsBinding.instance.addPostFrameCallback(_forgetRoom);
    if (!_messages.hasClients) return;
    // A new message is read from its beginning, even below older ones.
    final List<Object> before = oldWidget._told;
    final List<Object> told = widget._told;
    final int added = told.indexWhere(
      (Object message) => !before.contains(message),
    );
    if (added < 0 && told.length == before.length) return;
    _messages.jumpTo(0);
    if (added > 0) {
      WidgetsBinding.instance.addPostFrameCallback((_) => _readFrom(added));
    }
  }

  void _readFrom(int message) {
    final RenderObject? list = _list.currentContext?.findRenderObject();
    if (list is! RenderFlex || !_messages.hasClients) return;
    final RenderBox shown = list.getChildrenAsList()[message];
    _messages.jumpTo(
      math.min(
        (shown.parentData! as FlexParentData).offset.dy,
        _messages.position.maxScrollExtent,
      ),
    );
  }

  @override
  void dispose() {
    _messages.dispose();
    _within.dispose();
    super.dispose();
  }

  /// The page on the screen.
  Rect? get _page {
    final RenderObject? page = _within.context?.findRenderObject();
    return page is RenderBox && page.hasSize
        ? page.localToGlobal(Offset.zero) & page.size
        : null;
  }

  /// How far down the page the control that has the focus begins.
  double? get _focused {
    final FocusNode? focused = FocusManager.instance.primaryFocus;
    final Rect? page = _page;
    return _within.hasFocus && focused?.context != null && page != null
        ? focused!.rect.top - page.top
        : null;
  }

  /// How far down the page its main action begins.
  double? get _mainAction {
    final RenderObject? action = _main?.findRenderObject();
    final Rect? page = _page;
    return action is RenderBox && action.hasSize && page != null
        ? action.localToGlobal(Offset.zero).dy - page.top
        : null;
  }

  /// The room above what the user acts on: the control that has the focus and
  /// the place last used, or else what the page is for. Null when none is in
  /// sight.
  double? _roomAbove() {
    final double height = _page?.height ?? 0;
    double? roomAbove(double? top) =>
        // A list keeps the field being typed in, scrolled away, at no place.
        top == null || !(top >= 0 && top <= height)
        ? null
        : math.max(0, top - 8);
    return switch ((roomAbove(_focused), roomAbove(_used))) {
      // What was just pressed goes before the field still being filled in.
      (_, final double used) => used,
      (final double focused, _) => focused,
      _ => roomAbove(_mainAction),
    };
  }

  /// Whether a field of the page is being filled in.
  bool get _typing =>
      _within.hasFocus &&
      FocusManager.instance.primaryFocus?.context
              ?.findAncestorStateOfType<EditableTextState>() !=
          null;

  /// The height the messages may take of [height]. What is typed keeps a whole
  /// field: where the keyboard leaves no room for both, it goes first, and the
  /// messages are there again once it closes.
  double _mostOf(double height) {
    final TextScaler text = MediaQuery.textScalerOf(context);
    final bool low = height < text.scale(PageMessages.lowPage);
    final double most =
        height *
        (widget.action == null || low
            ? PageMessages.share
            : PageMessages.shareWithAction);
    if (!_typing) return most;
    final double left = math.min(most, height - text.scale(24) - 32);
    return left < text.scale(20) + 36 ? 0 : left;
  }

  void _pressed(PointerDownEvent event) {
    final double most = MediaQuery.textScalerOf(
      context,
    ).scale(2 * kMinInteractiveDimension);
    final HitTestResult hit = HitTestResult();
    WidgetsBinding.instance.hitTestInView(hit, event.position, event.viewId);
    // The control begins above the finger: it is the first box there that is
    // high enough for one.
    double above = most;
    for (final HitTestEntry entry in hit.path) {
      final HitTestTarget target = entry.target;
      if (target is RenderBox &&
          target.size.height >= kMinInteractiveDimension) {
        above = math.min(most, target.globalToLocal(event.position).dy);
        break;
      }
    }
    _used = math.max(0, event.localPosition.dy - above);
  }

  KeyEventResult _keyed(FocusNode _, KeyEvent event) {
    if (event is KeyDownEvent) _used = _focused;
    return KeyEventResult.ignored;
  }

  void _resized(double change) {
    _room.change = change;
    WidgetsBinding.instance.addPostFrameCallback(_forgetRoom);
  }

  void _forgetRoom(Duration _) => _room
    ..change = 0
    ..header = 0
    ..above = null;

  bool _scrolled(ScrollUpdateNotification notification) {
    if (notification.metrics.axis == Axis.vertical) _used = null;
    return false;
  }

  Widget _aligned(Widget child) => Center(
    child: ConstrainedBox(
      constraints: BoxConstraints(maxWidth: widget.maxWidth),
      child: child,
    ),
  );

  Widget _messagesIn(double height) {
    final double most = _mostOf(height);
    // The messages then scroll above it.
    final bool actionInSight =
        widget.action != null &&
        !DeviceProfile.of(context).television &&
        most >=
            MediaQuery.textScalerOf(context).scale(PageMessages.lowPage) *
                PageMessages.shareWithAction;
    final Widget action = Align(
      alignment: AlignmentDirectional.centerEnd,
      child: widget.action,
    );
    return ConstrainedBox(
      constraints: BoxConstraints(maxHeight: most),
      child: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: <Widget>[
          Flexible(
            child: Scrollbar(
              controller: _messages,
              thumbVisibility: true,
              child: SingleChildScrollView(
                key: const ValueKey('page-messages'),
                controller: _messages,
                padding: EdgeInsets.fromLTRB(
                  widget.margin,
                  12,
                  widget.margin,
                  4,
                ),
                child: _aligned(
                  Column(
                    key: _list,
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    spacing: 12,
                    children: <Widget>[
                      ...widget.others,
                      if (widget.notice case final AppNotice notice)
                        NoticeCard(
                          notice: notice,
                          onDismiss: widget.onNoticeDismissed!,
                        ),
                      ...widget.reminders,
                      if (widget.action != null && !actionInSight) action,
                    ],
                  ),
                ),
              ),
            ),
          ),
          if (actionInSight)
            Padding(
              padding: EdgeInsets.fromLTRB(widget.margin, 4, widget.margin, 4),
              child: _aligned(action),
            ),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) => LayoutBuilder(
    builder: (BuildContext context, BoxConstraints constraints) => Column(
      mainAxisSize: MainAxisSize.min,
      // The page stays the first scrolled area of the tree, message or not.
      verticalDirection: VerticalDirection.up,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: <Widget>[
        Flexible(
          child: Focus(
            focusNode: _within,
            canRequestFocus: false,
            skipTraversal: true,
            includeSemantics: false,
            onKeyEvent: _keyed,
            child: Listener(
              onPointerDown: _pressed,
              child: NotificationListener<ScrollUpdateNotification>(
                onNotification: _scrolled,
                child: ScrollConfiguration(
                  behavior: _behavior,
                  child: widget.child,
                ),
              ),
            ),
          ),
        ),
        // Laid out before the page all the same, which then knows what is left.
        _ResizeReporter(
          onResized: _resized,
          child: widget._tells
              ? _messagesIn(constraints.maxHeight)
              : const SizedBox.shrink(),
        ),
      ],
    ),
  );
}

/// What a page is for, among all it shows. The page opens on it when it opens
/// with a message, and a message that comes before anything was done leaves it
/// in place, as [PageMessages] does what was just used.
class PageMainAction extends StatefulWidget {
  const PageMainAction({super.key, required this.child});

  final Widget child;

  @override
  State<PageMainAction> createState() => _PageMainActionState();
}

class _PageMainActionState extends State<PageMainAction> {
  _PageMessagesState? _page;

  @override
  void initState() {
    super.initState();
    final _PageMessagesState? page = _page = context
        .findAncestorStateOfType<_PageMessagesState>();
    page?._main = context;
    if (page == null || !page.widget._tells) return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) context.findRenderObject()?.showOnScreen();
    });
  }

  @override
  void dispose() {
    if (identical(_page?._main, context)) _page?._main = null;
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => widget.child;
}

/// What comes and goes at the beginning of a page while its messages do: they
/// make up for it too, so that what follows stays in place on the screen.
class PageHeader extends StatelessWidget {
  const PageHeader({super.key, required this.child});

  final Widget child;

  @override
  Widget build(BuildContext context) {
    final _MessageRoom? room = context
        .findAncestorStateOfType<_PageMessagesState>()
        ?._room;
    return _ResizeReporter(
      onResized: (double change) => room?.header += change,
      child: child,
    );
  }
}

/// What the messages take from the page or give back to it.
class _MessageRoom {
  /// In the layout in progress, or 0.
  double change = 0;

  /// The same for what the [PageHeader] of the page takes or gives back.
  double header = 0;

  /// See [_PageMessagesState._roomAbove].
  double? above;
}

/// Moves a page by what the messages above it take, so that its content stays
/// in place on the screen. A page still at its beginning, where the user has
/// done nothing and nothing else is to be kept in sight, simply starts lower.
class _KeepInPlace extends ScrollPhysics {
  const _KeepInPlace(this.room, {super.parent});

  final _MessageRoom room;

  @override
  _KeepInPlace applyTo(ScrollPhysics? ancestor) =>
      _KeepInPlace(room, parent: buildParent(ancestor));

  @override
  double adjustPositionForNewDimensions({
    required ScrollMetrics oldPosition,
    required ScrollMetrics newPosition,
    required bool isScrolling,
    required double velocity,
  }) {
    final double taken =
        oldPosition.viewportDimension - newPosition.viewportDimension;
    final double change = room.change;
    // The keyboard, a rotation or another list resizes for its own reasons.
    if (newPosition.axis != Axis.vertical ||
        taken == 0 ||
        taken.sign != change.sign ||
        taken.abs() > change.abs() + 0.5) {
      return super.adjustPositionForNewDimensions(
        oldPosition: oldPosition,
        newPosition: newPosition,
        isScrolling: isScrolling,
        velocity: velocity,
      );
    }
    final double header = room.header;
    room
      ..change = 0
      ..header = 0;
    final double pixels = newPosition.pixels;
    final double move = taken < 0
        ? taken
        : math.min(
            taken,
            room.above ?? (pixels > newPosition.minScrollExtent ? taken : 0),
          );
    return clampDouble(
      pixels + move + (move != 0 ? header : 0),
      newPosition.minScrollExtent,
      newPosition.maxScrollExtent,
    );
  }
}

/// Tells how much its child's height changed, before what follows it is laid
/// out.
class _ResizeReporter extends SingleChildRenderObjectWidget {
  const _ResizeReporter({required this.onResized, required super.child});

  final ValueChanged<double> onResized;

  @override
  RenderObject createRenderObject(BuildContext context) =>
      _RenderResizeReporter(onResized);

  @override
  void updateRenderObject(
    BuildContext context,
    _RenderResizeReporter renderObject,
  ) => renderObject.onResized = onResized;
}

class _RenderResizeReporter extends RenderProxyBox {
  _RenderResizeReporter(this.onResized);

  ValueChanged<double> onResized;
  double? _height;

  @override
  void performLayout() {
    super.performLayout();
    final double change = size.height - (_height ?? size.height);
    _height = size.height;
    if (change != 0) onResized(change);
  }
}
