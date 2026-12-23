import 'package:flutter/widgets.dart';

import '../core/device_profile.dart';
import 'remote_reading.dart';

/// Gives a TV remote's focus to the main action of a page, so that OK acts on
/// it at once: when the page opens, then each time the [action] changes.
///
/// `autofocus` takes it wherever the button is. A list drops its buttons out
/// of sight and builds them again, for instance when the keyboard comes and
/// goes: the button of a page under another one, or below what the screen
/// shows, would take the focus and OK would press what nobody sees.
class MainActionFocus extends StatefulWidget {
  const MainActionFocus({super.key, this.action, required this.builder});

  /// What the button does now.
  final Object? action;

  /// Builds the button around the focus to give it: none on a phone.
  final Widget Function(BuildContext context, FocusNode? focus) builder;

  @override
  State<MainActionFocus> createState() => _MainActionFocusState();
}

class _MainActionFocusState extends State<MainActionFocus> {
  final FocusNode _focus = FocusNode(debugLabel: 'main-action');
  ModalRoute<Object?>? _route;

  /// Not given yet. Under another page, it waits for that page to close.
  bool _wanted = true;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    // Told again when a page opens over this one or closes.
    _route = ModalRoute.of(context);
    if (_wanted) _giveAfterLayout();
  }

  @override
  void didUpdateWidget(MainActionFocus oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.action == widget.action) return;
    _wanted = true;
    _giveAfterLayout();
  }

  @override
  void dispose() {
    _focus.dispose();
    super.dispose();
  }

  void _giveAfterLayout() =>
      WidgetsBinding.instance.addPostFrameCallback((_) => _give());

  void _give() {
    if (!mounted || !_wanted || _route?.isCurrent == false) return;
    _wanted = false;
    // Never taken from another control, as with `autofocus`.
    if (_focus.context == null ||
        _focus.enclosingScope?.focusedChild != null ||
        !isInSight(_focus)) {
      return;
    }
    _focus.requestFocus();
    // Whole, when the edge of the screen cuts it.
    _focus.context!.findRenderObject()!.showOnScreen();
  }

  @override
  Widget build(BuildContext context) => widget.builder(
    context,
    DeviceProfile.of(context).television ? _focus : null,
  );
}
