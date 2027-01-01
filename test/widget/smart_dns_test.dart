// SmartDNS on screen: its card under the ad blocker in the account screen,
// then its page, where the address of the home is authorized, replaced and
// removed, with what the service refuses, on a phone and with a TV remote.
import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/app_theme.dart';
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/device_profile.dart';
import 'package:fuzevpn_android/core/dns_filter.dart';
import 'package:fuzevpn_android/core/repositories.dart';
import 'package:fuzevpn_android/core/smart_dns.dart';
import 'package:fuzevpn_android/features/home/home_shell.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/app_localization_delegates.dart';
import 'package:fuzevpn_android/widgets/remote_focus.dart';
import 'package:fuzevpn_android/widgets/television_remote.dart';

import '../session/support/session_harness.dart';

const _idle = VpnRuntimeState(phase: VpnRuntimePhase.idle);
const _home = '81.2.69.160';
const _elsewhere = '198.51.100.24';

const _noIp = 'Aucune adresse autorisée pour le moment.';
const _matches = 'Ce réseau est autorisé.';
const _allow = 'Autoriser cette adresse';
const _replace = 'Remplacer par cette adresse';
const _vpnOn =
    'Déconnectez le VPN pour voir et autoriser l’adresse de votre réseau.';
const _loadFailed = 'Ce réglage n’a pas pu être chargé. Réessayez.';
const _unavailable = 'Momentanément indisponible. Votre choix est conservé.';
const _limited =
    'Vous avez atteint la limite de changements d’adresse. Réessayez plus '
    'tard.';
const _otherVpn =
    'Un autre VPN est actif : cette adresse est peut-être la sienne, pas celle '
    'de votre domicile.';
const _notPublic =
    'Ce réseau n’a pas d’adresse publique qui lui soit propre : elle ne peut '
    'pas être autorisée.';

final _card = find.byKey(const ValueKey('smart-dns'));
final _page = find.byKey(const ValueKey('smart-dns-page'));
final _authorize = find.byKey(const ValueKey('smart-dns-authorize'));
final _authorizedIp = find.byKey(const ValueKey('smart-dns-authorized-ip'));
final _currentIp = find.byKey(const ValueKey('smart-dns-current-ip'));
final _remove = find.byKey(const ValueKey('smart-dns-remove'));
final _addressFailure = find.byKey(const ValueKey('smart-dns-address-failure'));
final _nodeFailure = find.byKey(const ValueKey('smart-dns-node-failure'));

Finder _node(String id) => find.byKey(ValueKey('smart-dns-node-$id'));

/// A signed-in account on the home network, VPN off; the server holds
/// [authorized] for it, if anything.
Future<SessionHarness> _account({
  String? authorized,
  VpnRuntimeState tunnel = _idle,
}) async {
  final h = SessionHarness();
  h.store.activeUser = 'registered-b';
  h.store.accountSessions['registered-b'] = session('token-b');
  h.store.deviceIds['registered-b'] = 'device-a';
  h.tunnel.state = tunnel;
  h.api.smartDnsStatus = h.api.smartDnsWith(
    ip: authorized,
    keepIp: authorized != null,
  );
  await h.controller.initialize();
  expect(h.controller.isSignedIn, isTrue, reason: observe(h));
  return h;
}

Widget _app(
  VpnAppController controller, {
  required Widget Function() home,
  DeviceProfile device = DeviceProfile.handheld,
  Locale locale = const Locale('fr'),
}) => AnimatedBuilder(
  animation: controller,
  builder: (_, _) => MaterialApp(
    debugShowCheckedModeBanner: false,
    locale: locale,
    supportedLocales: AppLanguages.supportedLocales,
    localeListResolutionCallback: AppLanguages.resolve,
    localizationsDelegates: AppLocalizationDelegates.all,
    theme: FuzeVpnTheme.light(),
    // As the app wraps its pages.
    builder: (BuildContext context, Widget? child) => DeviceProfileScope(
      profile: device,
      child: RemoteFocusHighlight(
        child: device.television ? TelevisionRemote(child: child!) : child!,
      ),
    ),
    home: home(),
  ),
);

Future<void> _showAccount(
  WidgetTester tester,
  SessionHarness h, {
  DeviceProfile device = DeviceProfile.handheld,
}) async {
  addTearDown(h.close);
  await tester.pumpWidget(
    _app(
      h.controller,
      device: device,
      home: () => Scaffold(body: AccountPage(controller: h.controller)),
    ),
  );
  await tester.pumpAndSettle();
}

Future<void> _showPage(
  WidgetTester tester,
  SessionHarness h, {
  Locale locale = const Locale('fr'),
  DeviceProfile device = DeviceProfile.handheld,
}) async {
  addTearDown(h.close);
  await tester.pumpWidget(
    _app(
      h.controller,
      locale: locale,
      device: device,
      home: () => SmartDnsPage(controller: h.controller),
    ),
  );
  await tester.pumpAndSettle();
}

/// The page opened from its card in the account screen, as a user does.
Future<void> _openFromCard(WidgetTester tester) async {
  await _reveal(tester, _card);
  await tester.tap(find.byKey(const ValueKey('smart-dns-open')));
  await tester.pumpAndSettle();
  expect(_page, findsOneWidget);
}

/// The page opened from the whole app, which reads again on a return to it.
Future<void> _openFromHome(WidgetTester tester, SessionHarness h) async {
  addTearDown(h.close);
  await tester.pumpWidget(
    _app(h.controller, home: () => HomeShell(controller: h.controller)),
  );
  await tester.pumpAndSettle();
  await tester.tap(find.text('Compte').last);
  await tester.pumpAndSettle();
  final Finder open = find.byKey(const ValueKey('smart-dns-open'));
  for (
    var drag = 0;
    drag < 30 && open.hitTestable().evaluate().isEmpty;
    drag++
  ) {
    await tester.dragFrom(const Offset(400, 400), const Offset(0, -150));
    await tester.pumpAndSettle();
  }
  await tester.tap(open);
  await tester.pumpAndSettle();
  expect(_page, findsOneWidget);
}

Future<void> _leavePage(WidgetTester tester) async {
  tester.state<NavigatorState>(find.byType(Navigator).first).pop();
  await tester.pumpAndSettle();
  expect(_page, findsNothing);
}

Future<void> _reveal(WidgetTester tester, Finder target) async {
  await tester.scrollUntilVisible(
    target,
    200,
    scrollable: find.byType(Scrollable).first,
  );
  await tester.pumpAndSettle();
}

List<String> _requests(SessionHarness h) =>
    h.api.smartDnsCalls.map(((String, String) call) => call.$1).toList();

/// Whether the control that holds the primary focus is inside [target].
bool _focusIn(Finder target) {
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

/// Presses the remote's down arrow until the focus is inside [target].
Future<void> _arrowDownTo(WidgetTester tester, Finder target) =>
    _arrowTo(tester, target, LogicalKeyboardKey.arrowDown);

/// Presses the remote's up arrow until the focus is inside [target].
Future<void> _arrowUpTo(WidgetTester tester, Finder target) =>
    _arrowTo(tester, target, LogicalKeyboardKey.arrowUp);

Future<void> _arrowTo(
  WidgetTester tester,
  Finder target,
  LogicalKeyboardKey arrow,
) async {
  for (var press = 0; press < 40 && !_focusIn(target); press++) {
    await tester.sendKeyEvent(arrow);
    await tester.pumpAndSettle();
  }
  expect(
    _focusIn(target),
    isTrue,
    reason:
        'the remote never reached $target; focus on '
        '${FocusManager.instance.primaryFocus?.context?.widget}',
  );
}

void main() {
  group('carte du compte', () {
    testWidgets('sous le bloqueur de publicité, avec l’état du compte', (
      tester,
    ) async {
      final h = await _account();
      await _showAccount(tester, h);
      await _reveal(tester, _card);
      // Both cards in view.
      await tester.drag(find.byType(Scrollable).first, const Offset(0, 200));
      await tester.pumpAndSettle();
      final adBlocker = find.byKey(const ValueKey('ad-blocker'));
      expect(adBlocker, findsOneWidget);
      expect(
        tester.getTopLeft(_card).dy,
        greaterThan(tester.getBottomLeft(adBlocker).dy),
      );
      expect(
        find.descendant(of: _card, matching: find.text('SmartDNS')),
        findsOneWidget,
      );
      expect(
        find.text(
          'Regardez vos services de streaming sur une TV ou une console qui '
          'ne peut pas utiliser de VPN, depuis votre réseau domestique.',
        ),
        findsOneWidget,
      );
      expect(find.text(_noIp), findsOneWidget);
      expect(h.api.smartDnsCalls, <(String, String)>[('GET', 'token-b')]);
      expect(tester.takeException(), isNull);
    });

    testWidgets('montre l’adresse autorisée', (tester) async {
      final h = await _account(authorized: _home);
      await _showAccount(tester, h);
      await _reveal(tester, _card);
      expect(find.text('Adresse autorisée · $_home'), findsOneWidget);
    });

    testWidgets('absente pour un invité, sans rien demander', (tester) async {
      final h = SessionHarness.guest(session('guest-token'), tunnel: _idle);
      h.store.deviceIds['guest-a'] = 'device-a';
      await h.controller.initialize();
      await _showAccount(tester, h);
      await _reveal(tester, find.text('Protection réseau'));
      expect(_card, findsNothing);
      expect(find.text('SmartDNS'), findsNothing);
      expect(h.api.smartDnsCalls, isEmpty);
    });

    testWidgets('retirée quand le service ne la propose pas à la session', (
      tester,
    ) async {
      final h = await _account();
      h.api.onSmartDns = (_) async => throw const ApiException(
        statusCode: 409,
        errorCode: 'account_login_required',
      );
      await _showAccount(tester, h);
      await _reveal(tester, find.text('Protection réseau'));
      expect(_requests(h), <String>['GET']);
      expect(_card, findsNothing);
      expect(tester.takeException(), isNull);
    });

    testWidgets('signale une lecture échouée, relue depuis la page', (
      tester,
    ) async {
      final h = await _account(authorized: _home);
      h.api.onSmartDns = (_) async => throw const ApiNetworkException();
      await _showAccount(tester, h);
      await _reveal(tester, _card);
      expect(
        find.descendant(of: _card, matching: find.text(_loadFailed)),
        findsOneWidget,
      );

      await tester.tap(find.byKey(const ValueKey('smart-dns-open')));
      await tester.pumpAndSettle();
      expect(_page, findsOneWidget);
      expect(
        find.byKey(const ValueKey('smart-dns-load-failed')),
        findsOneWidget,
      );
      expect(_authorizedIp, findsNothing);

      h.api.onSmartDns = null;
      await tester.tap(find.byKey(const ValueKey('smart-dns-retry')));
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('smart-dns-load-failed')), findsNothing);
      expect(
        find.descendant(of: _authorizedIp, matching: find.text(_home)),
        findsOneWidget,
      );
      expect(find.text(_matches), findsOneWidget);
      expect(tester.takeException(), isNull);
    });

    testWidgets('dit qu’il faut une IPv4 quand seul ce chemin échoue', (
      tester,
    ) async {
      const ipv4Required =
          'SmartDNS a besoin d’une adresse IPv4, et ce réseau n’en fournit '
          'pas.';
      final h = await _account(authorized: _home);
      h.api.onSmartDns = (_) async =>
          throw const ApiNetworkException(stage: 'connect', family: 'ipv4');
      await _showAccount(tester, h);
      await _reveal(tester, _card);
      expect(
        find.descendant(of: _card, matching: find.text(ipv4Required)),
        findsOneWidget,
      );
      await tester.tap(find.byKey(const ValueKey('smart-dns-open')));
      await tester.pumpAndSettle();
      expect(find.text(ipv4Required), findsOneWidget);
      expect(find.text(_loadFailed), findsNothing);

      // Another network: the same button reads again.
      h.api.onSmartDns = null;
      await tester.tap(find.byKey(const ValueKey('smart-dns-retry')));
      await tester.pumpAndSettle();
      expect(find.text(ipv4Required), findsNothing);
      expect(
        find.descendant(of: _authorizedIp, matching: find.text(_home)),
        findsOneWidget,
      );
      expect(tester.takeException(), isNull);
    });

    testWidgets('sur une TV, sous le bloqueur, ouverte à la télécommande', (
      tester,
    ) async {
      tester.view.physicalSize = const Size(1920, 1080);
      tester.view.devicePixelRatio = 2;
      addTearDown(tester.view.reset);
      final h = await _account();
      await _showAccount(
        tester,
        h,
        device: const DeviceProfile(television: true),
      );
      // A TV has no VPN settings card: the section starts with the blocker.
      expect(find.text('Protection réseau'), findsNothing);
      final open = find.byKey(const ValueKey('smart-dns-open'));
      await _arrowDownTo(tester, open);
      expect(find.byKey(const ValueKey('remote-focus-ring')), findsOneWidget);
      expect(
        tester.getTopLeft(_card).dy,
        greaterThan(
          tester.getBottomLeft(find.byKey(const ValueKey('ad-blocker'))).dy,
        ),
      );

      await tester.sendKeyEvent(LogicalKeyboardKey.select);
      await tester.pumpAndSettle();
      expect(_page, findsOneWidget);

      // The remote reaches the address of this network and authorizes it.
      await _arrowDownTo(tester, _authorize);
      await tester.sendKeyEvent(LogicalKeyboardKey.select);
      await tester.pumpAndSettle();
      expect(_requests(h), containsAllInOrder(<String>['GET', 'PUT ip']));
      expect(h.controller.smartDns?.ip, _home);
      expect(find.text(_matches), findsOneWidget);
      // A TV has nowhere to paste an address.
      expect(find.byTooltip('Copier'), findsNothing);

      // Further down, nothing is skipped: the removal, then each server.
      for (final Finder next in <Finder>[
        _remove,
        _node(SmartDnsStatus.defaultChoice),
        _node(smartDnsLondon.id),
      ]) {
        await _arrowDownTo(tester, next);
      }
      final philadelphia = _node(smartDnsPhiladelphia.id);
      await tester.sendKeyEvent(LogicalKeyboardKey.arrowDown);
      await tester.pumpAndSettle();
      expect(_focusIn(philadelphia), isTrue);
      await tester.sendKeyEvent(LogicalKeyboardKey.select);
      await tester.pumpAndSettle();
      expect(h.controller.smartDns?.choice, smartDnsPhiladelphia.id);
      expect(tester.takeException(), isNull);
    });

    testWidgets('sur une TV, le bloqueur au-dessus d’elle garde la place de la '
        'télécommande', (tester) async {
      tester.view.physicalSize = const Size(1920, 1080);
      tester.view.devicePixelRatio = 2;
      addTearDown(tester.view.reset);
      final h = await _account();
      final release = Completer<void>();
      h.api.onUpdateDnsFilter = (_, bool adBlocking) async {
        await release.future;
        return DnsFilterSettings(adBlocking: adBlocking, available: true);
      };
      await _showAccount(
        tester,
        h,
        device: const DeviceProfile(television: true),
      );
      final blocker = find.byKey(const ValueKey('ad-blocker-switch'));
      await _arrowDownTo(tester, blocker);
      await tester.sendKeyEvent(LogicalKeyboardKey.select);
      await tester.pump(const Duration(milliseconds: 500));
      expect(h.controller.adBlockerBusy, isTrue);
      expect(_focusIn(blocker), isTrue, reason: 'pendant l’enregistrement');
      // A second press meanwhile asks for nothing more.
      await tester.sendKeyEvent(LogicalKeyboardKey.select);
      await tester.pump(const Duration(milliseconds: 500));
      release.complete();
      await tester.pumpAndSettle();
      expect(h.api.dnsFilterCalls.map(((String, String) call) => call.$1), [
        'GET',
        'PUT true',
      ]);
      expect(h.controller.adBlocking, isTrue);
      expect(_focusIn(blocker), isTrue);
      expect(find.byKey(const ValueKey('remote-focus-ring')), findsOneWidget);
    });
  });

  group('sur une TV, une page plus longue que l’écran', () {
    testWidgets('la télécommande en montre le bas, puis en ramène le haut', (
      tester,
    ) async {
      tester.view.physicalSize = const Size(1920, 1080);
      tester.view.devicePixelRatio = 2;
      addTearDown(tester.view.reset);
      final h = await _account(authorized: _home);
      // As many servers as the service offers: they outgrow the screen.
      final SmartDnsStatus offer = h.api.smartDnsStatus;
      h.api.smartDnsStatus = SmartDnsStatus(
        available: offer.available,
        eligible: offer.eligible,
        dnsServers: offer.dnsServers,
        ip: offer.ip,
        currentIp: offer.currentIp,
        changesLeft: offer.changesLeft,
        nextChangeAt: offer.nextChangeAt,
        choice: offer.choice,
        effectiveNode: offer.effectiveNode,
        fallback: offer.fallback,
        defaultNode: offer.defaultNode,
        nodes: <SmartDnsNode>[
          ...offer.nodes,
          for (var index = 1; index <= 15; index++)
            SmartDnsNode(
              id: 'node-$index',
              displayName: 'Serveur $index',
              countryCode: 'FR',
            ),
        ],
        services: offer.services,
      );
      await _showPage(tester, h, device: const DeviceProfile(television: true));
      final services = find.byKey(const ValueKey('smart-dns-services'));
      final description = find.byKey(const ValueKey('smart-dns-description'));
      final Rect list = tester.getRect(find.byType(Scrollable).first);

      // Nothing can be pressed after the last server: the remote still
      // stops on what follows it, and the page shows it whole.
      await _arrowDownTo(tester, _node('node-15'));
      expect(find.text('Netflix').hitTestable(), findsNothing);
      await tester.sendKeyEvent(LogicalKeyboardKey.arrowDown);
      await tester.pumpAndSettle();
      expect(
        _focusIn(find.byKey(const ValueKey('smart-dns-services-stop'))),
        isTrue,
      );
      expect(find.byKey(const ValueKey('remote-focus-ring')), findsOneWidget);
      expect(find.text('Netflix').hitTestable(), findsOneWidget);
      expect(tester.getRect(services).bottom, lessThanOrEqualTo(list.bottom));
      expect(h.controller.smartDns?.choice, SmartDnsStatus.defaultChoice);

      // Back up, nothing is skipped: the addresses to enter, the removal,
      // then the top of the page returns, with the authorized address.
      await _arrowUpTo(
        tester,
        find.byKey(const ValueKey('smart-dns-servers-stop')),
      );
      expect(find.text(offer.dnsServers.first).hitTestable(), findsOneWidget);
      await tester.sendKeyEvent(LogicalKeyboardKey.arrowUp);
      await tester.pumpAndSettle();
      expect(_focusIn(_remove), isTrue);
      expect(find.text(_home).hitTestable(), findsNothing);
      await tester.sendKeyEvent(LogicalKeyboardKey.arrowUp);
      await tester.pumpAndSettle();
      expect(_focusIn(description), isTrue);
      expect(tester.getRect(description).top, greaterThanOrEqualTo(list.top));
      expect(find.text(_home).hitTestable(), findsOneWidget);
      expect(find.text(_matches).hitTestable(), findsOneWidget);
      expect(_requests(h), <String>['GET']);
      expect(tester.takeException(), isNull);
    });

    /// The page on a TV, with the remote on [control], pressed while the
    /// answers wait for the completer returned.
    Future<Completer<void>> pressOnTv(
      WidgetTester tester,
      SessionHarness h,
      Finder control,
    ) async {
      tester.view.physicalSize = const Size(1920, 1080);
      tester.view.devicePixelRatio = 2;
      addTearDown(tester.view.reset);
      final release = Completer<void>();
      h.api
        ..onAuthorizeSmartDnsIp = ((_) async {
          await release.future;
          throw const ApiException(statusCode: 429, errorCode: 'rate_limited');
        })
        ..onChooseSmartDnsNode = ((_, String node) async {
          await release.future;
          return h.api.smartDnsStatus = h.api.smartDnsWith(choice: node);
        });
      await _showPage(tester, h, device: const DeviceProfile(television: true));
      await _arrowDownTo(tester, control);
      await tester.sendKeyEvent(LogicalKeyboardKey.select);
      await tester.pump(const Duration(milliseconds: 200));
      await tester.pump(const Duration(milliseconds: 200));
      expect(h.controller.smartDnsBusy, isTrue);
      expect(_focusIn(control), isTrue, reason: 'pendant l’enregistrement');
      return release;
    }

    testWidgets('choisir un serveur garde la place de la télécommande', (
      tester,
    ) async {
      final h = await _account(authorized: _home);
      final london = _node(smartDnsLondon.id);
      final Completer<void> release = await pressOnTv(tester, h, london);
      expect(tester.widget<ListTile>(london).selected, isTrue);
      // Another server pressed meanwhile is not asked for.
      final philadelphia = _node(smartDnsPhiladelphia.id);
      Future<void> press(LogicalKeyboardKey key) async {
        await tester.sendKeyEvent(key);
        await tester.pump(const Duration(milliseconds: 500));
      }

      await press(LogicalKeyboardKey.arrowDown);
      expect(_focusIn(philadelphia), isTrue);
      await press(LogicalKeyboardKey.select);
      expect(tester.widget<ListTile>(london).selected, isTrue);
      await press(LogicalKeyboardKey.arrowUp);
      expect(_focusIn(london), isTrue);
      release.complete();
      await tester.pumpAndSettle();
      expect(_requests(h), <String>['GET', 'PUT ${smartDnsLondon.id}']);
      expect(h.controller.smartDns?.choice, smartDnsLondon.id);
      expect(_focusIn(london), isTrue);
      expect(find.byKey(const ValueKey('remote-focus-ring')), findsOneWidget);
      // The next arrow goes on from there.
      await tester.sendKeyEvent(LogicalKeyboardKey.arrowDown);
      await tester.pumpAndSettle();
      expect(_focusIn(philadelphia), isTrue);
      expect(tester.takeException(), isNull);
    });

    testWidgets('une autorisation refusée garde la place de la télécommande', (
      tester,
    ) async {
      final h = await _account(authorized: _elsewhere);
      final Completer<void> release = await pressOnTv(tester, h, _authorize);
      // A second press meanwhile asks for nothing more.
      await tester.sendKeyEvent(LogicalKeyboardKey.select);
      await tester.pump();
      release.complete();
      await tester.pumpAndSettle();
      // Refused each of the three times.
      expect(_requests(h), <String>[
        'GET',
        for (var asked = 0; asked < 3; asked++) ...['GET', 'PUT ip'],
      ]);
      expect(_addressFailure, findsOneWidget);
      expect(_focusIn(_authorize), isTrue);
      expect(find.byKey(const ValueKey('remote-focus-ring')), findsOneWidget);
      expect(tester.takeException(), isNull);
    });

    testWidgets('sur un téléphone, ces blocs ne prennent pas le focus', (
      tester,
    ) async {
      final h = await _account(authorized: _home);
      await _showPage(tester, h);
      for (final String block in <String>[
        'smart-dns-description',
        'smart-dns-servers-stop',
        'smart-dns-services-stop',
      ]) {
        final Finder stop = find.byKey(ValueKey(block));
        await _reveal(tester, stop);
        Widget? inside;
        tester
            .element(stop)
            .visitChildren((Element child) => inside = child.widget);
        expect(inside, isNot(isA<Focus>()), reason: block);
      }
    });
  });

  group('adresse du domicile', () {
    testWidgets('autorise l’adresse affichée', (tester) async {
      final h = await _account();
      await _showPage(tester, h);
      expect(find.text(_noIp), findsOneWidget);
      expect(find.text('Adresse de ce réseau'), findsOneWidget);
      expect(
        find.descendant(of: _currentIp, matching: find.text(_home)),
        findsOneWidget,
      );
      expect(find.widgetWithText(FilledButton, _allow), findsOneWidget);
      expect(find.byKey(const ValueKey('smart-dns-home-hint')), findsOneWidget);
      expect(_remove, findsNothing);

      final Completer<void> release = Completer<void>();
      h.api.onAuthorizeSmartDnsIp = (_) async {
        await release.future;
        return h.api.smartDnsStatus = h.api.smartDnsWith(
          ip: _home,
          changesLeft: 2,
        );
      };
      await tester.tap(_authorize);
      await tester.pump();
      await tester.pump();
      // One change at a time.
      expect(find.byKey(const ValueKey('smart-dns-progress')), findsOneWidget);
      expect(tester.widget<FilledButton>(_authorize).onPressed, isNull);
      release.complete();
      await tester.pumpAndSettle();

      expect(_requests(h), <String>['GET', 'GET', 'PUT ip']);
      expect(find.byKey(const ValueKey('smart-dns-progress')), findsNothing);
      expect(
        find.descendant(of: _authorizedIp, matching: find.text(_home)),
        findsOneWidget,
      );
      expect(find.text(_matches), findsOneWidget);
      expect(_authorize, findsNothing);
      expect(_remove, findsOneWidget);
      expect(tester.takeException(), isNull);
    });

    testWidgets('remplace l’adresse d’un autre réseau', (tester) async {
      final h = await _account(authorized: _elsewhere);
      await _showPage(tester, h);
      expect(
        find.descendant(of: _authorizedIp, matching: find.text(_elsewhere)),
        findsOneWidget,
      );
      expect(find.widgetWithText(FilledButton, _replace), findsOneWidget);
      await tester.tap(_authorize);
      await tester.pumpAndSettle();
      expect(
        find.descendant(of: _authorizedIp, matching: find.text(_home)),
        findsOneWidget,
      );
      expect(find.text(_matches), findsOneWidget);
    });

    testWidgets('n’autorise pas une adresse qui a changé depuis', (
      tester,
    ) async {
      final h = await _account();
      await _showPage(tester, h);
      // The phone left the home Wi-Fi after the address was shown.
      h.api.smartDnsCallerIp = _elsewhere;
      await tester.tap(_authorize);
      await tester.pumpAndSettle();
      expect(_requests(h), <String>['GET', 'GET']);
      expect(find.text(_noIp), findsOneWidget);
      expect(
        find.descendant(of: _currentIp, matching: find.text(_elsewhere)),
        findsOneWidget,
      );
      expect(
        find.text('Ce choix n’a pas pu être enregistré. Réessayez.'),
        findsOneWidget,
      );
    });

    testWidgets('dit quand une autre adresse a été autorisée', (tester) async {
      final h = await _account();
      await _showPage(tester, h);
      // The network changes between the check and the authorization.
      h.api.onAuthorizeSmartDnsIp = (_) async {
        h.api.smartDnsCallerIp = _elsewhere;
        return h.api.smartDnsStatus = h.api.smartDnsWith(ip: _elsewhere);
      };
      await tester.tap(_authorize);
      await tester.pumpAndSettle();
      expect(
        find.descendant(of: _authorizedIp, matching: find.text(_elsewhere)),
        findsOneWidget,
      );
      expect(
        find.descendant(
          of: _addressFailure,
          matching: find.text(
            'Le réseau a changé entre-temps : vérifiez l’adresse autorisée.',
          ),
        ),
        findsOneWidget,
      );
      expect(
        find.text('Ce choix n’a pas pu être enregistré. Réessayez.'),
        findsNothing,
      );
    });

    testWidgets('VPN d’une autre app : averti, sans rien bloquer', (
      tester,
    ) async {
      final h = await _account();
      h.tunnel.anotherVpn = true;
      h.api.smartDnsCallerIp = _elsewhere;
      await _showPage(tester, h);
      expect(find.text(_otherVpn), findsOneWidget);
      expect(tester.widget<FilledButton>(_authorize).onPressed, isNotNull);

      // Authorized all the same: a VPN that filters on the device keeps the
      // address of the network.
      await tester.tap(_authorize);
      await tester.pumpAndSettle();
      expect(find.text(_matches), findsOneWidget);
      expect(find.text(_otherVpn), findsOneWidget);

      // That VPN stopped, the next read no longer mentions it.
      h.tunnel.anotherVpn = false;
      h.api.smartDnsCallerIp = _home;
      await h.controller.refreshSmartDns();
      await tester.pumpAndSettle();
      expect(find.text(_otherVpn), findsNothing);
      expect(
        find.descendant(of: _currentIp, matching: find.text(_home)),
        findsOneWidget,
      );
    });

    testWidgets('un refus reste sur le réseau et la visite où il a eu lieu', (
      tester,
    ) async {
      final h = await _account();
      h.api.smartDnsCallerIp = _elsewhere;
      await _showAccount(tester, h);
      await _openFromCard(tester);
      h.api.onAuthorizeSmartDnsIp = (_) async => throw const ApiException(
        statusCode: 409,
        errorCode: 'smartdns_ip_not_public',
      );
      await tester.tap(_authorize);
      await tester.pumpAndSettle();
      expect(find.text(_notPublic), findsOneWidget);

      // The page opened again, even while nothing can be read.
      await _leavePage(tester);
      h.api.onSmartDns = (_) async => throw const ApiNetworkException();
      await _openFromCard(tester);
      expect(
        find.byKey(const ValueKey('smart-dns-load-failed')),
        findsOneWidget,
      );
      expect(_addressFailure, findsNothing);

      h.api
        ..onSmartDns = null
        ..smartDnsCallerIp = _home;
      await tester.tap(find.byKey(const ValueKey('smart-dns-retry')));
      await tester.pumpAndSettle();
      expect(
        find.descendant(of: _currentIp, matching: find.text(_home)),
        findsOneWidget,
      );
      expect(_addressFailure, findsNothing);
    });

    testWidgets('service retiré pendant la confirmation de retrait', (
      tester,
    ) async {
      final h = await _account(authorized: _home);
      await _openFromHome(tester, h);
      await tester.tap(_remove);
      await tester.pumpAndSettle();
      final dialog = find.byKey(const ValueKey('smart-dns-remove-dialog'));
      expect(dialog, findsOneWidget);

      final int before = _requests(h).length;
      h.api.onSmartDns = (_) async =>
          throw const ApiException(statusCode: 404, errorCode: 'not_found');
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
      expect(_requests(h).skip(before), <String>['GET']);
      expect(dialog, findsNothing);
      expect(_page, findsOneWidget);
      expect(find.text('SmartDNS indisponible'), findsOneWidget);
      expect(find.text(_home), findsNothing);
      expect(_remove, findsNothing);
      expect(_authorize, findsNothing);
      expect(find.byKey(const ValueKey('smart-dns-servers')), findsNothing);
      expect(find.byKey(const ValueKey('smart-dns-nodes')), findsNothing);
      expect(h.controller.isSignedIn, isTrue);
      await _leavePage(tester);
      expect(_card, findsNothing);
    });

    testWidgets('service retiré lors de la modification', (tester) async {
      final h = await _account(authorized: _home);
      await _showPage(tester, h);
      h.api.onRemoveSmartDnsIp = (_) async => throw const ApiException(
        statusCode: 409,
        errorCode: 'account_login_required',
      );
      await tester.tap(_remove);
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('smart-dns-remove-confirm')));
      await tester.pumpAndSettle();
      expect(_requests(h), <String>['GET', 'DELETE']);
      expect(find.text('SmartDNS indisponible'), findsOneWidget);
      expect(_authorizedIp, findsNothing);
      expect(_remove, findsNothing);
      expect(_authorize, findsNothing);
      expect(_addressFailure, findsNothing);
      expect(h.controller.isSignedIn, isTrue);
    });

    testWidgets('retrait confirmé pendant une relecture : il la suit', (
      tester,
    ) async {
      final h = await _account(authorized: _home);
      await _openFromHome(tester, h);
      await tester.tap(_remove);
      await tester.pumpAndSettle();

      // Another app, then back: the state is read again behind the question.
      final release = Completer<void>();
      h.api.onSmartDns = (_) async {
        await release.future;
        return h.api.smartDnsStatus = h.api.smartDnsWith();
      };
      final int before = _requests(h).length;
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pump();
      expect(_requests(h).skip(before), <String>['GET']);
      await tester.tap(find.byKey(const ValueKey('smart-dns-remove-confirm')));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 500));
      expect(
        find.byKey(const ValueKey('smart-dns-remove-dialog')),
        findsNothing,
      );
      expect(find.byKey(const ValueKey('smart-dns-progress')), findsOneWidget);
      release.complete();
      await tester.pumpAndSettle();
      expect(_requests(h).skip(before), <String>['GET', 'DELETE']);
      expect(find.text(_noIp), findsOneWidget);
      expect(_remove, findsNothing);
    });

    testWidgets('retire l’adresse après confirmation', (tester) async {
      final h = await _account(authorized: _home);
      await _showPage(tester, h);
      await tester.tap(_remove);
      await tester.pumpAndSettle();
      expect(
        find.text(
          'Retirer l’adresse autorisée ? SmartDNS cessera de fonctionner sur '
          'les appareils de votre domicile.',
        ),
        findsOneWidget,
      );
      await tester.tap(find.widgetWithText(TextButton, 'Annuler'));
      await tester.pumpAndSettle();
      expect(_requests(h), <String>['GET']);
      expect(_authorizedIp, findsOneWidget);

      await tester.tap(_remove);
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const ValueKey('smart-dns-remove-confirm')));
      await tester.pumpAndSettle();
      expect(_requests(h), <String>['GET', 'DELETE']);
      expect(find.text(_noIp), findsOneWidget);
      expect(find.widgetWithText(FilledButton, _allow), findsOneWidget);
      expect(_remove, findsNothing);
      expect(tester.takeException(), isNull);
    });

    testWidgets('VPN actif : rien à autoriser, puis relu à son arrêt', (
      tester,
    ) async {
      final h = await _account(tunnel: connectedAt(frankfurt));
      // Through the tunnel, the service sees one of its own servers.
      h.api.smartDnsCallerIp = '203.0.113.9';
      await _showPage(tester, h);
      expect(find.text(_vpnOn), findsOneWidget);
      expect(_currentIp, findsNothing);
      expect(_authorize, findsNothing);
      expect(find.text('203.0.113.9'), findsNothing);

      h.api.smartDnsCallerIp = _home;
      h.tunnel.emit(_idle);
      await tester.pumpAndSettle();
      expect(find.text(_vpnOn), findsNothing);
      expect(
        find.descendant(of: _currentIp, matching: find.text(_home)),
        findsOneWidget,
      );
      expect(tester.widget<FilledButton>(_authorize).onPressed, isNotNull);
      expect(tester.takeException(), isNull);
    });

    testWidgets('VPN tout juste arrêté : jamais pris pour celui d’une autre '
        'app', (tester) async {
      final h = await _account(tunnel: connectedAt(frankfurt));
      await _showPage(tester, h);
      // Android may still route the app through the tunnel that is closing
      // when the read leaves; no longer when it is answered.
      h.tunnel.anotherVpn = true;
      h.api.onSmartDns = (_) async {
        h.tunnel.anotherVpn = false;
        return h.api.smartDnsWith();
      };
      h.tunnel.emit(_idle);
      await tester.pumpAndSettle();
      expect(_requests(h), <String>['GET', 'GET']);
      expect(
        find.descendant(of: _currentIp, matching: find.text(_home)),
        findsOneWidget,
      );
      expect(find.text(_otherVpn), findsNothing);

      // The VPN of another app started during a read is mentioned.
      h.api.onSmartDns = (_) async {
        h.tunnel.anotherVpn = true;
        return h.api.smartDnsWith();
      };
      await h.controller.refreshSmartDns();
      await tester.pumpAndSettle();
      expect(find.text(_otherVpn), findsOneWidget);
    });

    const refusals = <(int, String, String)>[
      (409, 'smartdns_ip_is_vpn', _vpnOn),
      (
        409,
        'smartdns_ipv4_required',
        'SmartDNS a besoin d’une adresse IPv4, et ce réseau n’en fournit pas.',
      ),
      (409, 'smartdns_ip_not_public', _notPublic),
      (
        409,
        'smartdns_ip_taken',
        'Cette adresse est déjà autorisée par un autre compte.',
      ),
      (409, 'smartdns_ip_unverified', 'Réessayez dans quelques instants.'),
      (429, 'rate_limited', 'Réessayez dans quelques instants.'),
      (429, 'smartdns_ip_change_limited', _limited),
    ];
    for (final (int statusCode, String code, String message) in refusals) {
      testWidgets('refus $code', (tester) async {
        final h = await _account();
        await _showPage(tester, h);
        h.api.onAuthorizeSmartDnsIp = (_) async =>
            throw ApiException(statusCode: statusCode, errorCode: code);
        await tester.tap(_authorize);
        await tester.pumpAndSettle();
        expect(
          find.descendant(
            of: find.byKey(const ValueKey('smart-dns-address-failure')),
            matching: find.text(message),
          ),
          findsOneWidget,
        );
        // Said once, and the address is still not authorized.
        expect(find.text(message), findsOneWidget);
        expect(find.text(_noIp), findsOneWidget);
        expect(
          tester.widget<FilledButton>(_authorize).onPressed,
          code == 'smartdns_ip_change_limited' ? isNull : isNotNull,
        );
        expect(tester.takeException(), isNull);
      });
    }

    testWidgets('limite atteinte : le bouton attend', (tester) async {
      final h = await _account(authorized: _elsewhere);
      h.api.smartDnsStatus = h.api.smartDnsWith(changesLeft: 0);
      await _showPage(tester, h);
      expect(tester.widget<FilledButton>(_authorize).onPressed, isNull);
      expect(
        find.descendant(
          of: find.byKey(const ValueKey('smart-dns-limited')),
          matching: find.text(_limited),
          matchRoot: true,
        ),
        findsOneWidget,
      );
      // Removing the address stays possible.
      expect(tester.widget<OutlinedButton>(_remove).onPressed, isNotNull);
    });

    testWidgets('un refus est annoncé seul, sans relire la carte', (
      tester,
    ) async {
      final handle = tester.ensureSemantics();
      final h = await _account();
      await _showPage(tester, h);
      h.api.onAuthorizeSmartDnsIp = (_) async => throw const ApiException(
        statusCode: 409,
        errorCode: 'smartdns_ip_not_public',
      );
      await tester.tap(_authorize);
      await tester.pumpAndSettle();
      expect(
        tester.getSemantics(find.text(_notPublic)),
        matchesSemantics(label: _notPublic, isLiveRegion: true),
      );
      handle.dispose();
    });

    SmartDnsStatus limitedUntil(DateTime next) => SmartDnsStatus(
      available: true,
      eligible: true,
      dnsServers: const <String>['51.15.0.10'],
      ip: _elsewhere,
      currentIp: _home,
      changesLeft: 0,
      nextChangeAt: next,
    );

    testWidgets('limite atteinte : l’heure du prochain changement, puis le '
        'bouton revient seul', (tester) async {
      final h = await _account(authorized: _elsewhere);
      final DateTime now = DateTime.now();
      final DateTime next = now.add(const Duration(minutes: 5));
      h.api.onSmartDns = (_) async => limitedUntil(next.toUtc());
      await _showPage(tester, h);
      expect(find.text(_limited), findsOneWidget);
      final String hour = next.hour.toString().padLeft(2, '0');
      final String minute = next.minute.toString().padLeft(2, '0');
      expect(
        find.descendant(
          of: find.byKey(const ValueKey('smart-dns-next-change')),
          matching: find.textContaining(
            RegExp('^Prochain changement possible : .* $hour:$minute\$'),
          ),
          matchRoot: true,
        ),
        findsOneWidget,
      );
      await tester.pump(const Duration(minutes: 4));
      expect(_requests(h), <String>['GET']);

      // The service gives a change back at that time.
      h.api.onSmartDns = null;
      h.api.smartDnsStatus = h.api.smartDnsWith(changesLeft: 1);
      await tester.pump(const Duration(minutes: 1, seconds: 2));
      await tester.pumpAndSettle();
      expect(_requests(h), <String>['GET', 'GET']);
      expect(tester.widget<FilledButton>(_authorize).onPressed, isNotNull);
      expect(find.text(_limited), findsNothing);
      expect(find.byKey(const ValueKey('smart-dns-next-change')), findsNothing);
      // Nothing more is asked.
      await tester.pump(const Duration(hours: 1));
      expect(_requests(h), <String>['GET', 'GET']);
    });

    testWidgets('limite encore là à l’heure dite : relue chaque minute, '
        'jusqu’à une lecture échouée', (tester) async {
      final h = await _account(authorized: _elsewhere);
      // This device's clock is ahead of the service's.
      final DateTime next = DateTime.now().toUtc().subtract(
        const Duration(minutes: 3),
      );
      h.api.onSmartDns = (_) async => limitedUntil(next);
      await _showPage(tester, h);
      expect(find.text(_limited), findsOneWidget);
      // A moment already past is not announced.
      expect(find.byKey(const ValueKey('smart-dns-next-change')), findsNothing);
      await tester.pump(const Duration(seconds: 59));
      expect(_requests(h), <String>['GET']);
      await tester.pump(const Duration(seconds: 2));
      await tester.pumpAndSettle();
      expect(_requests(h), <String>['GET', 'GET']);

      h.api.onSmartDns = (_) async => throw const ApiNetworkException();
      await tester.pump(const Duration(minutes: 1, seconds: 1));
      await tester.pumpAndSettle();
      expect(_requests(h), hasLength(3));
      expect(
        find.byKey(const ValueKey('smart-dns-load-failed')),
        findsOneWidget,
      );
      await tester.pump(const Duration(minutes: 30));
      expect(_requests(h), hasLength(3));
    });

    testWidgets('limite encore là : rien n’est relu en arrière-plan, la '
        'relecture reprend au retour', (tester) async {
      final h = await _account(authorized: _elsewhere);
      final DateTime next = DateTime.now().toUtc().subtract(
        const Duration(minutes: 3),
      );
      h.api.onSmartDns = (_) async => limitedUntil(next);
      await _openFromHome(tester, h);
      final TestWidgetsFlutterBinding binding = tester.binding;
      binding
        ..handleAppLifecycleStateChanged(AppLifecycleState.inactive)
        ..handleAppLifecycleStateChanged(AppLifecycleState.hidden)
        ..handleAppLifecycleStateChanged(AppLifecycleState.paused);
      final int before = _requests(h).length;
      await tester.pump(const Duration(hours: 1));
      expect(_requests(h), hasLength(before));

      binding
        ..handleAppLifecycleStateChanged(AppLifecycleState.hidden)
        ..handleAppLifecycleStateChanged(AppLifecycleState.inactive)
        ..handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
      expect(_requests(h), hasLength(before + 1));
      await tester.pump(const Duration(minutes: 1, seconds: 1));
      await tester.pumpAndSettle();
      expect(_requests(h), hasLength(before + 2));
    });

    testWidgets('limite atteinte par un refus, puis levée à la réouverture', (
      tester,
    ) async {
      final h = await _account();
      await _showAccount(tester, h);
      await _openFromCard(tester);
      h.api.onAuthorizeSmartDnsIp = (_) async => throw const ApiException(
        statusCode: 429,
        errorCode: 'smartdns_ip_change_limited',
        retryAfterSeconds: 3600,
      );
      await tester.tap(_authorize);
      await tester.pumpAndSettle();
      expect(find.text(_limited), findsOneWidget);
      expect(
        find.byKey(const ValueKey('smart-dns-next-change')),
        findsOneWidget,
      );
      expect(tester.widget<FilledButton>(_authorize).onPressed, isNull);

      await _leavePage(tester);
      await _openFromCard(tester);
      expect(h.controller.smartDns?.changesLeft, 3);
      expect(tester.widget<FilledButton>(_authorize).onPressed, isNotNull);
      expect(find.text(_limited), findsNothing);
    });

    testWidgets('sans abonnement actif, rien ne se modifie', (tester) async {
      final h = await _account();
      await _showPage(tester, h);
      h.api.onAuthorizeSmartDnsIp = (_) async => throw const ApiException(
        statusCode: 403,
        errorCode: 'subscription_required',
      );
      await tester.tap(_authorize);
      await tester.pumpAndSettle();
      expect(
        find.descendant(
          of: find.byKey(const ValueKey('smart-dns-inactive')),
          matching: find.text('Aucun abonnement actif.'),
        ),
        findsOneWidget,
      );
      expect(tester.widget<FilledButton>(_authorize).onPressed, isNull);
      await _reveal(tester, _node(smartDnsPhiladelphia.id));
      expect(
        tester.widget<ListTile>(_node(smartDnsPhiladelphia.id)).enabled,
        isFalse,
      );
    });

    testWidgets('service arrêté : l’état reste lisible', (tester) async {
      final h = await _account(authorized: _elsewhere);
      h.api.onSmartDns = (_) async => SmartDnsStatus(
        available: false,
        eligible: true,
        dnsServers: const <String>['51.15.0.10'],
        ip: _elsewhere,
        currentIp: _home,
      );
      await _showPage(tester, h);
      expect(
        find.descendant(
          of: find.byKey(const ValueKey('smart-dns-inactive')),
          matching: find.text(_unavailable),
        ),
        findsOneWidget,
      );
      expect(tester.widget<FilledButton>(_authorize).onPressed, isNull);
      await _reveal(tester, find.text('51.15.0.10'));
      // No server on offer, no service named: neither section shows.
      expect(find.byKey(const ValueKey('smart-dns-nodes')), findsNothing);
      expect(find.byKey(const ValueKey('smart-dns-services')), findsNothing);
    });

    testWidgets('adresse que le service ne peut pas établir', (tester) async {
      final h = await _account();
      h.api.smartDnsCallerIp = null;
      await _showPage(tester, h);
      expect(
        find.descendant(
          of: find.byKey(const ValueKey('smart-dns-current-unknown')),
          matching: find.text(_unavailable),
        ),
        findsOneWidget,
      );
      expect(_authorize, findsNothing);
    });

    testWidgets('réseau en IPv6 seulement', (tester) async {
      final h = await _account();
      h.api.onSmartDns = (_) async => SmartDnsStatus(
        available: true,
        eligible: true,
        currentIpIsIpv6: true,
      );
      await _showPage(tester, h);
      expect(
        find.descendant(
          of: find.byKey(const ValueKey('smart-dns-ipv6')),
          matching: find.textContaining('IPv4'),
        ),
        findsOneWidget,
      );
      expect(_authorize, findsNothing);
    });
  });

  group('adresses DNS, serveur et services', () {
    testWidgets('adresses à saisir, copiables sur un téléphone', (
      tester,
    ) async {
      final copied = <String>[];
      var refuse = false;
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        SystemChannels.platform,
        (MethodCall call) async {
          if (call.method == 'Clipboard.setData') {
            if (refuse) throw PlatformException(code: 'error');
            final arguments = call.arguments as Map<Object?, Object?>;
            copied.add(arguments['text']! as String);
          }
          return null;
        },
      );
      addTearDown(
        () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
          SystemChannels.platform,
          null,
        ),
      );
      final h = await _account(authorized: _home);
      await _showPage(tester, h);
      final second = find.byKey(const ValueKey('smart-dns-copy-51.15.0.11'));
      await _reveal(tester, second);
      expect(
        find.text(
          'Une fois votre adresse autorisée, saisissez ces adresses DNS dans '
          'les réglages réseau de votre TV, console ou routeur.',
        ),
        findsOneWidget,
      );
      expect(find.text('51.15.0.10'), findsOneWidget);
      expect(find.text('51.15.0.11'), findsOneWidget);
      expect(find.byTooltip('Copier'), findsNWidgets(2));
      await tester.tap(second);
      await tester.pumpAndSettle();
      expect(copied, <String>['51.15.0.11']);
      expect(
        find.descendant(of: second, matching: find.byIcon(Icons.check)),
        findsOneWidget,
      );

      // A screen reader hears that line, and nothing else of the card.
      final handle = tester.ensureSemantics();
      void announced(String text) => expect(
        tester.getSemantics(find.text(text)),
        matchesSemantics(label: text, isLiveRegion: true),
      );
      announced('Adresse copiée : 51.15.0.11');

      // The mark follows the last address copied.
      final first = find.byKey(const ValueKey('smart-dns-copy-51.15.0.10'));
      await tester.tap(first);
      await tester.pumpAndSettle();
      announced('Adresse copiée : 51.15.0.10');
      expect(find.byIcon(Icons.check), findsOneWidget);
      expect(
        find.descendant(of: first, matching: find.byIcon(Icons.check)),
        findsOneWidget,
      );

      refuse = true;
      await tester.tap(second);
      await tester.pumpAndSettle();
      expect(copied, <String>['51.15.0.11', '51.15.0.10']);
      announced(
        'Impossible de copier l’adresse. Saisissez-la telle qu’elle est '
        'affichée.',
      );
      expect(find.byIcon(Icons.check), findsNothing);
      handle.dispose();
      expect(tester.takeException(), isNull);
    });

    testWidgets('choisit un serveur, puis revient au choix automatique', (
      tester,
    ) async {
      final h = await _account(authorized: _home);
      await _showPage(tester, h);
      final philadelphia = _node(smartDnsPhiladelphia.id);
      final automatic = _node(SmartDnsStatus.defaultChoice);
      await _reveal(tester, philadelphia);
      expect(find.text('Serveurs'), findsOneWidget);
      expect(
        find.descendant(of: automatic, matching: find.text('Automatique')),
        findsOneWidget,
      );
      // The automatic choice names the server it stands for.
      expect(
        find.descendant(of: automatic, matching: find.text('Londres')),
        findsOneWidget,
      );
      expect(tester.widget<ListTile>(automatic).selected, isTrue);
      expect(tester.widget<ListTile>(philadelphia).selected, isFalse);

      await tester.tap(philadelphia);
      await tester.pumpAndSettle();
      expect(_requests(h).last, 'PUT ${smartDnsPhiladelphia.id}');
      expect(tester.widget<ListTile>(philadelphia).selected, isTrue);
      expect(tester.widget<ListTile>(automatic).selected, isFalse);
      expect(find.byKey(const ValueKey('smart-dns-fallback')), findsNothing);

      await tester.tap(automatic);
      await tester.pumpAndSettle();
      expect(_requests(h).last, 'PUT default');
      expect(tester.widget<ListTile>(automatic).selected, isTrue);
      expect(tester.takeException(), isNull);
    });

    testWidgets('serveur retiré de l’offre : le refus se lit sous la liste', (
      tester,
    ) async {
      final h = await _account(authorized: _home);
      await _showPage(tester, h);
      final philadelphia = _node(smartDnsPhiladelphia.id);
      await _reveal(tester, philadelphia);
      h.api.onChooseSmartDnsNode = (_, _) async => throw const ApiException(
        statusCode: 409,
        errorCode: 'smartdns_node_unavailable',
      );
      await tester.tap(philadelphia);
      await tester.pumpAndSettle();
      expect(
        find.descendant(
          of: find.byKey(const ValueKey('smart-dns-node-failure')),
          matching: find.text(
            'Ce serveur ne propose plus SmartDNS. Choisissez-en un autre.',
          ),
        ),
        findsOneWidget,
      );
      expect(
        find.byKey(const ValueKey('smart-dns-address-failure')),
        findsNothing,
      );
      expect(tester.widget<ListTile>(philadelphia).selected, isFalse);
    });

    testWidgets('refus d’un serveur arrivé après la fermeture de la page : '
        'sous la liste, jamais sous l’adresse', (tester) async {
      final h = await _account(authorized: _home);
      await _showAccount(tester, h);
      await _openFromCard(tester);
      final philadelphia = _node(smartDnsPhiladelphia.id);
      Future<void> reveal(Finder target) async {
        await tester.scrollUntilVisible(
          target,
          200,
          scrollable: find
              .descendant(of: _page, matching: find.byType(Scrollable))
              .first,
        );
        await tester.pump(const Duration(seconds: 1));
      }

      await reveal(philadelphia);
      final release = Completer<void>();
      h.api.onChooseSmartDnsNode = (_, _) async {
        await release.future;
        throw const ApiException(
          statusCode: 409,
          errorCode: 'smartdns_node_unavailable',
        );
      };
      await tester.tap(philadelphia);
      await tester.pump();

      // Left and opened again before the answer.
      tester.state<NavigatorState>(find.byType(Navigator).first).pop();
      await tester.pump(const Duration(seconds: 1));
      await tester.pump(const Duration(seconds: 1));
      expect(_page, findsNothing);
      await tester.tap(find.byKey(const ValueKey('smart-dns-open')));
      await tester.pump(const Duration(seconds: 1));
      await tester.pump(const Duration(seconds: 1));
      release.complete();
      await tester.pumpAndSettle();
      expect(find.text(_matches), findsOneWidget);
      expect(_addressFailure, findsNothing);
      await reveal(_nodeFailure);
      expect(_nodeFailure, findsOneWidget);

      // Opened once more, it is over.
      await _leavePage(tester);
      await _openFromCard(tester);
      expect(_addressFailure, findsNothing);
      await reveal(find.byKey(const ValueKey('smart-dns-services')));
      expect(_nodeFailure, findsNothing);
    });

    testWidgets('serveur choisi en panne : un autre répond', (tester) async {
      final h = await _account(authorized: _home);
      h.api.onSmartDns = (_) async => SmartDnsStatus(
        available: true,
        eligible: true,
        ip: _home,
        currentIp: _home,
        choice: smartDnsPhiladelphia.id,
        effectiveNode: smartDnsLondon,
        fallback: true,
        defaultNode: smartDnsLondon,
        nodes: const <SmartDnsNode>[smartDnsLondon, smartDnsPhiladelphia],
      );
      await _showPage(tester, h);
      final fallback = find.byKey(const ValueKey('smart-dns-fallback'));
      await _reveal(tester, fallback);
      expect(
        find.descendant(
          of: fallback,
          matching: find.text(
            'Le serveur choisi est indisponible. Un autre répond pour le '
            'moment.',
          ),
        ),
        findsOneWidget,
      );
    });

    testWidgets('services compatibles', (tester) async {
      final h = await _account(authorized: _home);
      await _showPage(tester, h);
      final services = find.byKey(const ValueKey('smart-dns-services'));
      await _reveal(tester, services);
      expect(
        find.descendant(
          of: services,
          matching: find.text('Services compatibles'),
        ),
        findsOneWidget,
      );
      expect(find.text('Netflix'), findsOneWidget);
      expect(find.text('BBC iPlayer'), findsOneWidget);
    });
  });

  group('mise en page', () {
    testWidgets('lisible à 320 dp et 200 %', (tester) async {
      tester.view.physicalSize = const Size(320, 915);
      tester.view.devicePixelRatio = 1;
      tester.platformDispatcher.textScaleFactorTestValue = 2;
      addTearDown(tester.view.reset);
      addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
      final h = await _account(authorized: _elsewhere);
      await _showAccount(tester, h);
      await _reveal(tester, _card);
      expect(tester.takeException(), isNull);
      // Taller than what the message kept above the page leaves of it: its
      // middle is below the screen.
      await tester.tapAt(
        tester.getTopLeft(find.byKey(const ValueKey('smart-dns-open'))) +
            const Offset(40, 40),
      );
      await tester.pumpAndSettle();
      expect(_page, findsOneWidget);
      for (final Finder target in <Finder>[
        _authorize,
        _remove,
        _node(smartDnsPhiladelphia.id),
        find.byKey(const ValueKey('smart-dns-services')),
      ]) {
        await tester.scrollUntilVisible(
          target,
          200,
          scrollable: find
              .descendant(of: _page, matching: find.byType(Scrollable))
              .first,
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
      }
    });

    testWidgets('en arabe, les adresses restent de gauche à droite', (
      tester,
    ) async {
      final h = await _account(authorized: _elsewhere);
      await _showPage(tester, h, locale: const Locale('ar'));
      expect(Directionality.of(tester.element(_page)), TextDirection.rtl);
      for (final String address in <String>[_elsewhere, _home]) {
        expect(
          tester.widget<Text>(find.text(address)).textDirection,
          TextDirection.ltr,
        );
      }
      expect(tester.takeException(), isNull);
    });
  });
}
