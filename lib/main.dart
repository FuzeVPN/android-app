import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import 'app.dart';
import 'core/device_profile.dart';
import 'widgets/third_party_notices.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  registerThirdPartyNotices();
  // Flutter handles the Android window; explicitly request edge-to-edge on
  // supported versions (API 29+). SafeAreas protect bars/cutouts on 15/16 too.
  final (_, DeviceProfile device) = await (
    SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge),
    DeviceProfile.load(),
  ).wait;
  runApp(FuzeVpnApp(device: device));
}
