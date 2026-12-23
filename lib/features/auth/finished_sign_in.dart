import 'package:flutter/material.dart';

/// Closes the sign-in shown under [context] once its account is admitted.
///
/// Shown, the page goes back to the first one. Covered by another page
/// (diagnostics, the languages, a link), it leaves alone from underneath: the
/// page over it stays, and Back no longer returns to a form that does nothing.
void closeFinishedSignIn(BuildContext context) {
  final ModalRoute<Object?>? route = ModalRoute.of(context);
  if (route == null || !route.isActive || route.isFirst) return;
  final NavigatorState navigator = Navigator.of(context);
  if (route.isCurrent) {
    navigator.popUntil((Route<dynamic> page) => page.isFirst);
  } else {
    navigator.removeRoute(route);
  }
}
