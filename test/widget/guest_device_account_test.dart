import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/app_theme.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/core/repositories.dart';
import 'package:fuzevpn_android/features/auth/auth_page.dart';
import 'package:fuzevpn_android/features/auth/guest_claim_page.dart';
import 'package:fuzevpn_android/features/home/home_shell.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/app_localization_delegates.dart';
import 'package:fuzevpn_android/l10n/generated/app_localizations.dart';
import 'package:fuzevpn_android/native_vpn_bridge.dart';

import '../support/welcome_ui_fixture.dart';

const _device = VpnDevice(
  deviceId: 'device-fixture',
  name: 'FuzeVPN — Android',
  location: null,
  createdAt: null,
);
const _guest = UserProfile(
  userId: 'guest-fixture',
  identityKind: 'guest',
  profileRedacted: true,
  canManageAccount: false,
  canClaimAccount: true,
  canUseVpn: true,
);

/// A phone whose guest became an account elsewhere.
const _claimedElsewhere = UserProfile(
  userId: 'guest-fixture',
  profileRedacted: true,
  canManageAccount: false,
);
const _account = UserProfile(
  userId: 'account-fixture',
  email: 'member@example.invalid',
);
final _copy = lookupAppLocalizations(const Locale('fr'));

void main() {
  for (final (String name, UserProfile profile, String action, Type page)
      in <(String, UserProfile, String, Type)>[
        ('a guest', _guest, _copy.action_createMyAccount, GuestClaimPage),
        (
          'a phone whose guest became an account',
          _claimedElsewhere,
          _copy.action_login,
          AuthenticationPage,
        ),
      ]) {
    group('$name,', () {
      testWidgets('is warned before it removes its device, and may take an '
          'account first', (tester) async {
        // The longest texts on the narrowest screen.
        tester.view.physicalSize = const Size(320, 720);
        tester.view.devicePixelRatio = 1;
        tester.platformDispatcher.textScaleFactorTestValue = 2;
        addTearDown(tester.view.reset);
        addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
        final controller = _AccountController(profile, devices: [_device]);
        addTearDown(controller.dispose);
        await tester.pumpWidget(
          _app(DeviceRow(device: _device, controller: controller)),
        );
        await tester.pumpAndSettle();
        await tester.tap(find.text(_copy.action_remove));
        await tester.pumpAndSettle();
        final dialog = find.byType(AlertDialog);
        Finder inDialog(String text) =>
            find.descendant(of: dialog, matching: find.text(text));
        expect(inDialog(_copy.dialog_removeCurrent), findsOneWidget);
        expect(inDialog(_copy.guest_removeDevice), findsOneWidget);
        expect(inDialog(_copy.action_cancel), findsOneWidget);
        expect(tester.takeException(), isNull);
        await tester.ensureVisible(inDialog(action));
        await tester.pumpAndSettle();
        await tester.tap(inDialog(action));
        await tester.pumpAndSettle();
        expect(dialog, findsNothing);
        expect(find.byType(page), findsOneWidget);
        expect(controller.removed, isEmpty);
      });

      testWidgets('may still remove its device', (tester) async {
        final controller = _AccountController(profile, devices: [_device]);
        addTearDown(controller.dispose);
        await tester.pumpWidget(
          _app(DeviceRow(device: _device, controller: controller)),
        );
        await tester.pumpAndSettle();
        await tester.tap(find.text(_copy.action_remove));
        await tester.pumpAndSettle();
        await tester.tap(
          find.widgetWithText(FilledButton, _copy.action_remove),
        );
        await tester.pumpAndSettle();
        expect(controller.removed, <VpnDevice>[_device]);
        expect(find.byType(page), findsNothing);
      });

      testWidgets('reads no count of places it cannot see', (tester) async {
        final controller = _AccountController(profile);
        addTearDown(controller.dispose);
        await _openDevices(tester, controller);
        expect(find.text(_copy.devices_used(0, 5)), findsNothing);
        expect(find.text(_copy.devices_empty), findsOneWidget);
        expect(find.text(_copy.devices_firstConnection), findsOneWidget);
        expect(find.text(_copy.guest_deviceBlocked), findsNothing);
      });

      testWidgets('is not promised a registration the server refuses', (
        tester,
      ) async {
        final controller = _AccountController(profile)
          ..deviceBlocked = true;
        addTearDown(controller.dispose);
        await _openDevices(tester, controller);
        expect(find.text(_copy.devices_firstConnection), findsNothing);
        expect(find.text(_copy.guest_deviceBlocked), findsOneWidget);
      });

      for (final message in [
        'guest.deviceBlocked',
        'guest.deviceLimit',
        'guest.deviceHeld',
      ]) {
        testWidgets('finds its account under "$message"', (tester) async {
          final controller = await _connectionPage(tester, profile, message);
          final button = find.byKey(const ValueKey('connection-error-account'));
          expect(
            find.descendant(of: button, matching: find.text(action)),
            findsOneWidget,
          );
          await tester.ensureVisible(button);
          await tester.pumpAndSettle();
          await tester.tap(button);
          await tester.pumpAndSettle();
          expect(find.byType(page), findsOneWidget);
          expect(tester.takeException(), isNull);
          controller.dispose();
        });
      }
    });
  }

  testWidgets('a guest who cannot create an account may open one', (
    tester,
  ) async {
    final controller = await _connectionPage(
      tester,
      const UserProfile(
        userId: 'guest-fixture',
        identityKind: 'guest',
        canClaimAccount: false,
      ),
      'guest.deviceBlocked',
    );
    await tester.tap(find.byKey(const ValueKey('connection-error-account')));
    await tester.pumpAndSettle();
    expect(find.byType(AuthenticationDialog), findsOneWidget);
    controller.dispose();
  });

  for (final (String button, UserProfile profile) in const [
    ('connection-error-account', _guest),
    ('guest-existing-subscriber-sign-in', _guest),
    ('redacted-sign-in', _claimedElsewhere),
  ]) {
    testWidgets('"$button" waits for any work that would refuse it', (
      tester,
    ) async {
      tester.view.physicalSize = const Size(800, 900);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.reset);
      final controller = _BusyController()
        ..profile = profile
        ..notice = const AppNotice(
          titleKey: 'notice.controller.title',
          messageKey: 'guest.deviceBlocked',
          arguments: {'code': 'device_revoked'},
        );
      await tester.pumpWidget(
        _app(
          ListenableBuilder(
            listenable: controller,
            builder: (_, _) => button == 'connection-error-account'
                ? ConnectionPage(
                    controller: controller,
                    onBrowseLocations: () {},
                  )
                : AccountPage(controller: controller),
          ),
        ),
      );
      final Finder entry = find.byKey(ValueKey(button), skipOffstage: false);
      for (final _Work? work in <_Work?>[null, ..._Work.values, null]) {
        controller.does(work);
        await tester.pump();
        expect(
          tester.widget<ButtonStyleButton>(entry).onPressed,
          work == null ? isNotNull : isNull,
          reason: '$work',
        );
      }
      await tester.pumpWidget(const SizedBox());
      controller.dispose();
    });
  }

  testWidgets('any other notice offers no account', (tester) async {
    final controller = await _connectionPage(
      tester,
      _guest,
      'guest.serviceUnavailable',
    );
    expect(
      find.byKey(const ValueKey('connection-error-account')),
      findsNothing,
    );
    controller.dispose();
  });

  testWidgets('an account keeps its count and its own warning', (tester) async {
    final controller = _AccountController(_account, devices: [_device]);
    addTearDown(controller.dispose);
    await _openDevices(tester, controller);
    expect(find.text(_copy.devices_used(1, 5)), findsOneWidget);
    await tester.ensureVisible(find.text(_copy.action_remove));
    await tester.pumpAndSettle();
    await tester.tap(find.text(_copy.action_remove));
    await tester.pumpAndSettle();
    expect(find.text(_copy.dialog_removeCurrent), findsOneWidget);
    expect(find.text(_copy.guest_removeDevice), findsNothing);
  });
}

Widget _app(Widget body) => MaterialApp(
  locale: const Locale('fr'),
  supportedLocales: AppLanguages.supportedLocales,
  localeListResolutionCallback: AppLanguages.resolve,
  localizationsDelegates: AppLocalizationDelegates.all,
  theme: FuzeVpnTheme.light(),
  home: Scaffold(body: body),
);

Future<void> _openDevices(
  WidgetTester tester,
  VpnAppController controller,
) async {
  // Small enough not to build the cards further down, whose services this
  // controller does not have.
  tester.view.physicalSize = const Size(400, 260);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  await tester.pumpWidget(_app(AccountPage(controller: controller)));
  await tester.pumpAndSettle();
  final entry = find.text(_copy.devices_manage);
  await tester.scrollUntilVisible(
    entry,
    160,
    scrollable: find.byType(Scrollable).first,
  );
  await tester.pumpAndSettle();
  await tester.tap(entry);
  await tester.pumpAndSettle();
}

Future<VpnAppController> _connectionPage(
  WidgetTester tester,
  UserProfile profile,
  String message,
) async {
  tester.view.physicalSize = const Size(800, 2400);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.reset);
  final controller =
      VpnAppController(
          api: _UnusedApi(),
          sessionStore: _UnusedStore(),
          preferences: _UnusedPreferences(),
          tunnel: _IdleTunnel(),
        )
        ..profile = profile
        ..notice = AppNotice(
          titleKey: 'notice.controller.title',
          messageKey: message,
          arguments: const {'code': 'device_revoked'},
        );
  await tester.pumpWidget(
    _app(
      ListenableBuilder(
        listenable: controller,
        builder: (_, _) =>
            ConnectionPage(controller: controller, onBrowseLocations: () {}),
      ),
    ),
  );
  await tester.pumpAndSettle();
  return controller;
}

class _AccountController extends WelcomeUiController {
  _AccountController(UserProfile owner, {List<VpnDevice> devices = const []})
    : _listed = DeviceList(limit: 5, devices: devices) {
    profile = owner;
  }

  final removed = <VpnDevice>[];
  final DeviceList _listed;
  @override
  DeviceList get deviceList => _listed;
  bool deviceBlocked = false;
  @override
  bool get deviceNeedsAccount => deviceBlocked;
  @override
  String? get currentDeviceId => _device.deviceId;
  @override
  bool get canRevokeDevice => true;
  @override
  bool get isLoadingDevices => false;
  @override
  bool get deviceListMayBeOutdated => false;
  @override
  Future<void> refreshDevices() async {}
  @override
  Future<bool> revokeDevice(VpnDevice device) async {
    removed.add(device);
    return true;
  }

  @override
  ThemeMode get themeMode => ThemeMode.light;
  @override
  SystemVpnProtection get systemProtection => const SystemVpnProtection();
  @override
  bool get diagnosticsPreferenceFailed => false;
}

enum _Work { guest, authentication, identity, connection }

class _BusyController extends VpnAppController {
  _BusyController()
    : super(
        api: _UnusedApi(),
        sessionStore: _UnusedStore(),
        preferences: _UnusedPreferences(),
        tunnel: _IdleTunnel(),
      );

  _Work? _work;
  void does(_Work? work) {
    _work = work;
    notifyListeners();
  }

  @override
  bool get isGuestActionBusy => _work == _Work.guest;
  @override
  bool get isAuthenticating => _work == _Work.authentication;
  @override
  bool get isIdentityBusy => _work == _Work.identity;
  @override
  bool get isConnecting => _work == _Work.connection;
}

class _UnusedApi extends Fake implements VpnApiRepository {}

class _UnusedStore extends Fake implements SecureSessionStore {}

class _UnusedPreferences extends Fake implements AppPreferenceStore {}

class _IdleTunnel extends Fake implements VpnTunnelGateway {
  @override
  Stream<VpnRuntimeState> get states => const Stream<VpnRuntimeState>.empty();
}
