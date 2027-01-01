import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/app_theme.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/core/repositories.dart';
import 'package:fuzevpn_android/features/home/home_shell.dart';
import 'package:fuzevpn_android/l10n/app_localization_delegates.dart';
import 'package:fuzevpn_android/l10n/generated/app_localizations.dart';
import 'package:fuzevpn_android/native_vpn_bridge.dart';
import 'package:intl/intl.dart';

import '../session/support/session_harness.dart';
import '../support/ui_capture.dart';

const Location _deviceLocation = Location(
  id: 'frankfurt-01',
  city: 'Frankfurt',
  countryCode: 'DE',
  displayName: 'Frankfurt 01',
);

VpnDevice _device(String id, String name) => VpnDevice(
  deviceId: id,
  name: name,
  location: _deviceLocation,
  createdAt: DateTime.utc(2026, 9, 29),
  profiles: const <VpnProfile>[
    VpnProfile(protocol: VpnProtocol.wireGuard, status: 'active'),
    VpnProfile(protocol: VpnProtocol.openVpn, status: 'active'),
  ],
);

void main() {
  setUpAll(() async {
    TestWidgetsFlutterBinding.ensureInitialized();
    await (FontLoader(
      'Archivo',
    )..addFont(rootBundle.load('assets/fonts/Archivo-Variable.ttf'))).load();
    await (FontLoader(
      'MaterialIcons',
    )..addFont(rootBundle.load('fonts/MaterialIcons-Regular.otf'))).load();
  });

  for (final String language in <String>['fr', 'en', 'es', 'de']) {
    for (final double width in <double>[320, 412]) {
      for (final bool dark in <bool>[false, true]) {
        testWidgets(
          'current device stays readable at 200% ($language, $width, dark=$dark)',
          (WidgetTester tester) async {
            tester.view.physicalSize = Size(width, 915);
            tester.view.devicePixelRatio = 1;
            tester.platformDispatcher.textScaleFactorTestValue = 2;
            addTearDown(tester.view.resetPhysicalSize);
            addTearDown(tester.view.resetDevicePixelRatio);
            addTearDown(
              tester.platformDispatcher.clearTextScaleFactorTestValue,
            );
            final VpnAppController controller = VpnAppController(
              api: _UnusedApi(),
              sessionStore: _UnusedStore(),
              preferences: _UnusedPreferences(),
              tunnel: _IdleTunnel(),
            )..currentDeviceId = 'current-device';
            addTearDown(controller.dispose);
            final VpnDevice device = _device(
              'current-device',
              'Redmi Note 13 Pro',
            );
            await tester.pumpWidget(
              MaterialApp(
                locale: Locale(language),
                supportedLocales: AppLocalizations.supportedLocales,
                localizationsDelegates: AppLocalizationDelegates.all,
                theme: dark ? FuzeVpnTheme.dark() : FuzeVpnTheme.light(),
                home: Scaffold(
                  body: SingleChildScrollView(
                    padding: const EdgeInsets.all(24),
                    child: DeviceRow(device: device, controller: controller),
                  ),
                ),
              ),
            );
            await tester.pumpAndSettle();
            expect(tester.takeException(), isNull);
            final AppLocalizations copy = AppLocalizations.of(
              tester.element(find.byType(DeviceRow)),
            );
            expect(find.text(copy.devices_thisDevice), findsOneWidget);
            expect(
              find.text(
                copy.devices_added(
                  DateFormat.yMd(language).format(device.createdAt!.toLocal()),
                ),
              ),
              findsOneWidget,
            );
            expect(find.textContaining('Frankfurt'), findsNothing);
            expect(find.textContaining('WireGuard'), findsNothing);
            expect(find.textContaining('OpenVPN'), findsNothing);
            final Size nameSize = tester.getSize(find.text(device.name));
            // A non-overflowing card can still crush its name into one-letter
            // lines. Preserve readable text and an accessible removal action.
            expect(nameSize.width, greaterThan(160));
            expect(nameSize.height, lessThan(140));
            expect(
              tester.getRect(find.byType(TextButton)).bottom,
              lessThan(915),
            );
          },
        );
      }
    }
  }

  testWidgets('removing a named device requires explicit confirmation', (
    WidgetTester tester,
  ) async {
    final _DeviceController controller = _DeviceController()
      ..currentDeviceId = 'current-device';
    addTearDown(controller.dispose);
    final VpnDevice device = _device('other-device', 'Ordinateur du salon');
    await tester.pumpWidget(_deviceApp(controller, device));
    await tester.pumpAndSettle();
    expect(find.text(device.name), findsOneWidget);
    expect(find.text('Cet appareil'), findsNothing);

    await tester.tap(find.widgetWithText(TextButton, 'Retirer'));
    await tester.pumpAndSettle();
    final AppLocalizations copy = AppLocalizations.of(
      tester.element(find.byType(AlertDialog)),
    );
    expect(find.text(copy.dialog_removeOther(device.name)), findsOneWidget);
    expect(find.textContaining('Frankfurt'), findsNothing);
    expect(find.textContaining('WireGuard'), findsNothing);
    expect(find.textContaining('OpenVPN'), findsNothing);
    expect(controller.revocationRequests, isEmpty);

    await tester.tap(find.widgetWithText(TextButton, 'Annuler'));
    await tester.pumpAndSettle();
    expect(find.byType(AlertDialog), findsNothing);
    expect(controller.revocationRequests, isEmpty);

    await tester.tap(find.widgetWithText(TextButton, 'Retirer'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, 'Retirer'));
    await tester.pumpAndSettle();
    expect(controller.revocationRequests, <VpnDevice>[device]);
    expect(tester.takeException(), isNull);
  });

  testWidgets('current-device removal retains its disconnection warning', (
    WidgetTester tester,
  ) async {
    final _DeviceController controller = _DeviceController()
      ..currentDeviceId = 'current-device';
    addTearDown(controller.dispose);
    final VpnDevice device = _device('current-device', 'FuzeVPN — Android');
    await tester.pumpWidget(_deviceApp(controller, device));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(TextButton, 'Retirer'));
    await tester.pumpAndSettle();
    final AppLocalizations copy = AppLocalizations.of(
      tester.element(find.byType(AlertDialog)),
    );
    expect(find.text(copy.dialog_removeCurrent), findsOneWidget);
    await tester.tap(find.widgetWithText(TextButton, 'Annuler'));
    await tester.pumpAndSettle();
    expect(controller.revocationRequests, isEmpty);
    expect(tester.takeException(), isNull);
  });

  // The same texts serve a phone, a tablet and a television.
  test('the texts about this device never call it a phone', () {
    for (final (Locale locale, Pattern phone) in <(Locale, Pattern)>[
      (const Locale('fr'), RegExp('téléphone', caseSensitive: false)),
      (const Locale('en'), RegExp('phone', caseSensitive: false)),
    ]) {
      final AppLocalizations copy = lookupAppLocalizations(locale);
      for (final String text in <String>[
        copy.dialog_removeCurrent,
        copy.dialog_signOutMessage,
        copy.verification_message,
        copy.devices_firstConnection,
        copy.language_system,
        copy.diagnostics_localLifetime,
      ]) {
        expect(text, isNot(contains(phone)));
      }
    }
  });

  testWidgets('simplified device list stays readable at 320dp and 200%', (
    WidgetTester tester,
  ) async {
    tester.view.physicalSize = const Size(320, 915);
    tester.view.devicePixelRatio = 1;
    tester.platformDispatcher.textScaleFactorTestValue = 2;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    final VpnAppController controller =
        VpnAppController(
            api: _UnusedApi(),
            sessionStore: _UnusedStore(),
            preferences: _UnusedPreferences(),
            tunnel: _IdleTunnel(),
          )
          ..currentDeviceId = 'current-device'
          ..deviceList = DeviceList(
            limit: 3,
            devices: <VpnDevice>[
              _device('current-device', 'FuzeVPN — Android'),
              _device('other-device', 'Ordinateur du salon'),
            ],
          );
    addTearDown(controller.dispose);
    await tester.pumpWidget(
      MaterialApp(
        locale: const Locale('fr'),
        supportedLocales: AppLocalizations.supportedLocales,
        localizationsDelegates: AppLocalizationDelegates.all,
        theme: FuzeVpnTheme.light(),
        home: Scaffold(body: AccountPage(controller: controller)),
      ),
    );
    await tester.pumpAndSettle();
    await tester.scrollUntilVisible(
      find.byKey(const ValueKey('account-devices')),
      240,
      scrollable: find.byType(Scrollable).first,
    );
    await tester.pumpAndSettle();
    await tester.tap(find.text('Gérer mes appareils'));
    await tester.pumpAndSettle();
    await tester.ensureVisible(find.byKey(const ValueKey('account-devices')));
    await tester.pumpAndSettle();
    final List<Image> images = tester
        .widgetList<Image>(find.byType(Image))
        .toList(growable: false);
    final BuildContext context = tester.element(find.byType(Scaffold));
    await tester.runAsync(() async {
      await Future.wait(
        images.map((image) => precacheImage(image.image, context)),
      );
    });
    await tester.pumpAndSettle();
    expect(find.byType(DeviceRow), findsNWidgets(2));
    expect(find.text('Cet appareil'), findsOneWidget);
    expect(find.textContaining('Frankfurt'), findsNothing);
    expect(find.textContaining('WireGuard'), findsNothing);
    expect(find.textContaining('OpenVPN'), findsNothing);
    for (final VpnDevice device in controller.deviceList.devices) {
      expect(tester.getSize(find.text(device.name)).width, greaterThan(200));
    }
    expect(tester.takeException(), isNull);
    await expectLater(
      find.byType(Scaffold),
      matchesGoldenFile(uiCapture.path('account_devices_simplified_200.png')),
    );
  }, tags: uiCapture.tag);

  testWidgets(
    'a list that could not be read again says so, at 320dp and 200%',
    (WidgetTester tester) async {
      tester.view.physicalSize = const Size(320, 915);
      tester.view.devicePixelRatio = 1;
      tester.platformDispatcher.textScaleFactorTestValue = 2;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      final VpnAppController controller = VpnAppController(
        api: _UnusedApi(),
        sessionStore: _UnusedStore(),
        preferences: _UnusedPreferences(),
        tunnel: _IdleTunnel(),
      );
      addTearDown(controller.dispose);
      await tester.pumpWidget(
        MaterialApp(
          locale: const Locale('fr'),
          supportedLocales: AppLocalizations.supportedLocales,
          localizationsDelegates: AppLocalizationDelegates.all,
          theme: FuzeVpnTheme.light(),
          home: Scaffold(
            body: ListenableBuilder(
              listenable: controller,
              builder: (_, _) => AccountPage(controller: controller),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.scrollUntilVisible(
        find.text('Gérer mes appareils'),
        240,
        scrollable: find.byType(Scrollable).first,
      );
      await tester.ensureVisible(find.text('Gérer mes appareils'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Gérer mes appareils'));
      await tester.pumpAndSettle();
      final Finder line = find.text('Cette liste n’est peut-être pas à jour.');
      expect(line, findsNothing);
      controller
        ..deviceListMayBeOutdated = true
        ..notifyListeners();
      await tester.pumpAndSettle();
      expect(line, findsOneWidget);
      expect(tester.takeException(), isNull);
    },
  );

  testWidgets('namesakes registered together are distinguishable when removing '
      'the second device', (tester) async {
    final (h, remove) = await _otherDevice(tester, namesakes: true);
    addTearDown(h.close);
    expect(find.text('Tablette'), findsNWidgets(2));
    expect(find.textContaining('#1 · Ajouté le'), findsOneWidget);
    final reference = tester
        .widget<Text>(find.textContaining('#2 · Ajouté le'))
        .data!;
    final created = h.controller.deviceList.devices.last.createdAt!.toLocal();
    expect(
      reference,
      endsWith(TimeOfDay.fromDateTime(created).format(tester.element(remove))),
    );
    expect(
      tester.getSemantics(remove).label,
      contains('Retirer, Tablette, $reference'),
    );
    await tester.tap(remove);
    await tester.pumpAndSettle();
    final dialog = find.byType(AlertDialog);
    expect(
      find.descendant(of: dialog, matching: find.text(reference)),
      findsOneWidget,
    );
    expect(
      find.descendant(of: dialog, matching: find.textContaining('#1')),
      findsNothing,
    );
    expect(h.api.revokedDevices, isEmpty);
    await tester.tap(find.widgetWithText(FilledButton, 'Retirer'));
    await tester.pumpAndSettle();
    expect(h.api.revokedDevices, [('token-b', 'device-b')]);
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('a device is not offered for removal during a connection', (
    tester,
  ) async {
    final (h, remove) = await _otherDevice(tester);
    expect(tester.widget<TextButton>(remove).onPressed, isNotNull);
    final registered = await _startConnecting(tester, h);
    expect(tester.widget<TextButton>(remove).onPressed, isNull);

    unawaited(h.controller.disconnect());
    registered.complete(deviceConfiguration);
    await tester.pumpAndSettle();
    expect(h.controller.isConnecting, isFalse);
    expect(tester.widget<TextButton>(remove).onPressed, isNotNull);
    await tester.pumpWidget(const SizedBox.shrink());
    await h.close();
  });

  testWidgets('nor while the tunnel stops for another location', (
    tester,
  ) async {
    final tunnel = _SlowTunnel();
    final (h, remove) = await _otherDevice(tester, tunnel: tunnel);
    tunnel.emit(
      VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
        locationId: frankfurt.id,
      ),
    );
    await tester.pump();
    expect(tester.widget<TextButton>(remove).onPressed, isNotNull);
    unawaited(h.controller.changeLocationAndConnect(paris));
    for (var turn = 0; turn < 10; turn++) {
      await tester.pump(const Duration(milliseconds: 50));
    }
    expect(h.controller.isConnecting, isFalse);
    expect(tester.widget<TextButton>(remove).onPressed, isNull);

    tunnel.stopped.complete();
    await tester.pumpAndSettle();
    expect(tester.widget<TextButton>(remove).onPressed, isNotNull);
    await tester.pumpWidget(const SizedBox.shrink());
    await h.close();
  });

  testWidgets('a removal confirmed once a connection began says it is not '
      'made', (tester) async {
    final (h, remove) = await _otherDevice(tester);
    await tester.tap(remove);
    await tester.pumpAndSettle();
    final registered = await _startConnecting(tester, h);
    await tester.tap(find.widgetWithText(FilledButton, 'Retirer'));
    for (var turn = 0; turn < 10; turn++) {
      await tester.pump(const Duration(milliseconds: 50));
    }
    expect(h.api.revokedDevices, isEmpty);
    expect(find.text('Suppression impossible').hitTestable(), findsOneWidget);
    expect(
      find.text('Réessayez dans quelques instants.').hitTestable(),
      findsOneWidget,
    );

    unawaited(h.controller.disconnect());
    registered.complete(deviceConfiguration);
    await tester.pumpAndSettle();
    await tester.pumpWidget(const SizedBox.shrink());
    await h.close();
  });
}

/// The account screen of a signed-in account with another device, down to the
/// button that removes it. The first start has yet to register this one.
Future<(SessionHarness, Finder)> _otherDevice(
  WidgetTester tester, {
  SessionTunnel? tunnel,
  bool namesakes = false,
}) async {
  tester.platformDispatcher.localesTestValue = const [Locale('fr')];
  addTearDown(tester.platformDispatcher.clearLocalesTestValue);
  final h = SessionHarness(gateway: tunnel);
  h.store.activeUser = 'registered-b';
  h.store.accountSessions['registered-b'] = session('token-b');
  h.api.onDevices = (_) async => DeviceList(
    limit: 5,
    devices: [
      if (namesakes) _device('device-a', 'Tablette'),
      _device('device-b', 'Tablette'),
    ],
  );
  await h.controller.initialize();
  await tester.pumpWidget(
    FuzeVpnApp(controller: h.controller, autoInitialize: false),
  );
  await tester.pumpAndSettle();
  await tester.tap(find.byIcon(Icons.person_outline));
  await tester.pumpAndSettle();
  final Finder list = find.text('Gérer mes appareils');
  await tester.scrollUntilVisible(
    list,
    200,
    scrollable: find
        .descendant(
          of: find.byType(AccountPage),
          matching: find.byType(Scrollable),
        )
        .first,
  );
  await tester.ensureVisible(list);
  await tester.pumpAndSettle();
  await tester.tap(list);
  await tester.pumpAndSettle();
  final Finder remove = find
      .descendant(
        of: find.widgetWithText(DeviceRow, 'Tablette'),
        matching: find.bySubtype<TextButton>(),
      )
      .last;
  await Scrollable.ensureVisible(tester.element(remove), alignment: .5);
  await tester.pumpAndSettle();
  return (h, remove);
}

/// A tunnel that takes its time to stop.
class _SlowTunnel extends SessionTunnel {
  final stopped = Completer<void>();

  @override
  Future<void> disconnect() async {
    await stopped.future;
    await super.disconnect();
  }
}

/// A start that waits for the server to register this device.
Future<Completer<DeviceConfiguration>> _startConnecting(
  WidgetTester tester,
  SessionHarness h,
) async {
  final answer = Completer<DeviceConfiguration>();
  h.api.onRegister = (_, _) => answer.future;
  unawaited(h.controller.connect());
  for (var turn = 0; turn < 10; turn++) {
    await tester.pump(const Duration(milliseconds: 50));
  }
  expect(h.controller.isConnecting, isTrue);
  return answer;
}

Widget _deviceApp(VpnAppController controller, VpnDevice device) => MaterialApp(
  locale: const Locale('fr'),
  supportedLocales: AppLocalizations.supportedLocales,
  localizationsDelegates: AppLocalizationDelegates.all,
  theme: FuzeVpnTheme.light(),
  home: Scaffold(
    body: SingleChildScrollView(
      padding: const EdgeInsets.all(24),
      child: DeviceRow(device: device, controller: controller),
    ),
  ),
);

class _DeviceController extends ChangeNotifier implements VpnAppController {
  @override
  UserProfile? profile;

  @override
  String? currentDeviceId;

  @override
  bool canRevokeDevice = true;

  final List<VpnDevice> revocationRequests = <VpnDevice>[];

  @override
  Future<bool> revokeDevice(VpnDevice device) async {
    revocationRequests.add(device);
    return true;
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _UnusedApi implements VpnApiRepository {
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _UnusedStore implements SecureSessionStore {
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _UnusedPreferences implements AppPreferenceStore {
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _IdleTunnel implements VpnTunnelGateway {
  @override
  Stream<VpnRuntimeState> get states => const Stream<VpnRuntimeState>.empty();

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
