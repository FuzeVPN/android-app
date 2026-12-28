// A guest whose access is over keeps the home page, and connects from there
// once it subscribed. A phone that cannot tell it for a while does not send
// this guest back to the welcome page until the next launch.
import 'package:flutter_test/flutter_test.dart';

import 'support/whole_app_rig.dart';

void main() {
  testWidgets('the home a guest had is read again on return', (tester) async {
    final app = WholeApp(tester);
    app.phone.keepGuest(device: false);
    app.server.subscribed.clear();
    app.refuse(
      Refusal.lasting(
        'phone:storageReadGuestOnboardingCompleted',
        'secure_storage_read_failed',
      ),
    );
    app.open();
    await app.play(app.controller.initialize);
    expect(app.controller.isSignedIn, isTrue);
    expect(app.controller.canShowHome, isFalse);

    app.refuse(null);
    await app.play(app.controller.onAppResumed);
    expect(app.controller.canShowHome, isTrue);
    expect(app.controller.profile?.canUseVpn, isFalse);
    await app.close();
  });
}
