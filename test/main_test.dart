import 'dart:async';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app.dart';
import 'package:fuzevpn_android/main.dart' as app;

void main() {
  for (final String held in <String>['edge-to-edge', 'device profile']) {
    testWidgets('main asks for both platform answers at once and waits for '
        'each (held: $held)', (tester) async {
      final messenger = tester.binding.defaultBinaryMessenger;
      const device = MethodChannel('com.fuzevpn/device');
      final asked = <String>[];
      // Never completed: the app itself is not started here.
      final never = Completer<Object?>().future;
      messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
        if (call.method != 'SystemChrome.setEnabledSystemUIMode') return null;
        asked.add('edge-to-edge');
        return held == 'edge-to-edge' ? never : null;
      });
      messenger.setMockMethodCallHandler(device, (call) async {
        asked.add('device profile');
        return held == 'device profile' ? never : null;
      });
      addTearDown(() {
        messenger.setMockMethodCallHandler(SystemChannels.platform, null);
        messenger.setMockMethodCallHandler(device, null);
      });

      unawaited(app.main());
      await tester.pump();

      expect(
        asked,
        unorderedEquals(<String>['edge-to-edge', 'device profile']),
      );
      expect(find.byType(FuzeVpnApp), findsNothing);
    });
  }
}
