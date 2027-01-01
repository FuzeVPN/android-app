import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/app_controller.dart';
import 'package:fuzevpn_android/app_theme.dart';
import 'package:fuzevpn_android/core/api_client.dart'
    show ApiClient, ApiHttpRequest, ApiHttpResponse, ApiHttpTransport;
import 'package:fuzevpn_android/core/api_exception.dart';
import 'package:fuzevpn_android/core/device_profile.dart';
import 'package:fuzevpn_android/core/models.dart';
import 'package:fuzevpn_android/core/repositories.dart';
import 'package:fuzevpn_android/features/home/home_shell.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/app_localization_delegates.dart';
import 'package:fuzevpn_android/l10n/generated/app_localizations.dart';
import 'package:fuzevpn_android/native_vpn_bridge.dart';
import 'package:fuzevpn_android/widgets/country_flag.dart';
import 'package:fuzevpn_android/widgets/notice_card.dart';
import 'package:fuzevpn_android/widgets/television_remote.dart';

import '../support/television_reading.dart';

const _paris = Location(
  id: 'paris-01',
  city: 'Paris',
  countryCode: 'FR',
  displayName: 'Paris',
  supportedProtocols: {VpnProtocol.wireGuard, VpnProtocol.openVpn},
);
const _saoPaulo = Location(
  id: 'sao-paulo-01',
  city: 'São Paulo',
  countryCode: 'BR',
  displayName: 'São Paulo',
  supportedProtocols: {VpnProtocol.wireGuard},
);
const _frankfurt = Location(
  id: 'frankfurt-01',
  city: 'Frankfurt',
  countryCode: 'DE',
  displayName: 'Frankfurt 01',
  supportedProtocols: {VpnProtocol.wireGuard, VpnProtocol.openVpn},
);
const _frankfurtTwo = Location(
  id: 'frankfurt-02',
  city: 'Frankfurt',
  countryCode: 'DE',
  displayName: 'Frankfurt 02',
  supportedProtocols: {VpnProtocol.openVpn},
);
const _catalog = [_paris, _saoPaulo, _frankfurt, _frankfurtTwo];
const _chisinau = Location(
  id: 'chisinau-01',
  city: 'Chisinau',
  countryCode: 'MD',
  displayName: 'Chisinau 01',
  supportedProtocols: {VpnProtocol.wireGuard, VpnProtocol.openVpn},
  p2pAllowed: true,
);
// Sorts after Frankfurt 01: the automatic choice for Frankfurt is not P2P.
const _frankfurtP2p = Location(
  id: 'frankfurt-p2p',
  city: 'Frankfurt',
  countryCode: 'DE',
  displayName: 'Frankfurt P2P',
  supportedProtocols: {VpnProtocol.wireGuard, VpnProtocol.openVpn},
  p2pAllowed: true,
);
const _p2pCatalog = [_paris, _chisinau, _frankfurt, _frankfurtP2p];
const _profile = UserProfile(
  userId: 'fixture-user',
  email: 'fixture@example.test',
  firstName: '',
  lastName: '',
  phone: '',
  addressLine1: '',
  addressLine2: '',
  postalCode: '',
  city: '',
  countryCode: 'FR',
);

void main() {
  group('P2P', () {
    Finder badge(String id) => find.byKey(ValueKey('p2p-$id'));

    _locationsTest(
      'the P2P chip browses only P2P servers, with the gold badge at each step',
      (tester, h) async {
        final semantics = tester.ensureSemantics();
        await h.mount(tester, searchAll: false);
        expect(
          find.descendant(
            of: find.byKey(const ValueKey('locations-filter-p2p')),
            matching: find.text('P2P'),
          ),
          findsOneWidget,
        );
        await _tap(tester, 'locations-filter-p2p');
        await tester.pumpAndSettle();

        expect(find.text('P2P'), findsWidgets);
        expect(
          find.byKey(const ValueKey('locations-breadcrumb')),
          findsOneWidget,
        );
        expect(
          tester
              .widget<Text>(find.byKey(const ValueKey('locations-breadcrumb')))
              .data,
          'P2P',
        );
        expect(find.byKey(const ValueKey('browse-country-FR')), findsNothing);
        expect(badge('country-MD'), findsOneWidget);
        expect(badge('country-DE'), findsOneWidget);
        expect(find.bySemanticsLabel(RegExp('P2P autorisé')), findsWidgets);

        await _tap(tester, 'browse-country-DE');
        await tester.pumpAndSettle();
        expect(badge('city-DE-frankfurt'), findsOneWidget);
        await _tap(tester, 'browse-city-DE-frankfurt');
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('location-frankfurt-p2p')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('location-frankfurt-01')),
          findsNothing,
        );
        expect(badge('location-frankfurt-p2p'), findsOneWidget);
        expect(find.text('P2P › Allemagne › Frankfurt'), findsOneWidget);

        // Back: city, country, then every location again.
        for (var i = 0; i < 3; i++) {
          await _tap(tester, 'locations-back');
          await tester.pumpAndSettle();
        }
        expect(
          tester
              .widget<ChoiceChip>(
                find.byKey(const ValueKey('locations-filter-all')),
              )
              .selected,
          isTrue,
        );
        expect(find.byKey(const ValueKey('browse-country-FR')), findsOneWidget);
        expect(h.tunnel.actions, isEmpty);
        semantics.dispose();
      },
      setup: (h) => h.api.catalog = _p2pCatalog,
    );

    _locationsTest(
      'incompatible P2P groups keep their badge and stay unselectable',
      (tester, h) async {
        h.controller.protocolPreference = ProtocolPreference.openVpn;
        await h.mount(tester, searchAll: false);
        await _tap(tester, 'locations-filter-p2p');
        await tester.pumpAndSettle();
        for (final id in ['country-BR', 'city-BR-sao paulo']) {
          expect(badge(id), findsOneWidget);
          expect(
            tester.widget<InkWell>(find.byKey(ValueKey('select-$id'))).onTap,
            isNull,
          );
          expect(
            find.text('Aucun serveur compatible disponible.'),
            findsOneWidget,
          );
          await _tap(tester, 'browse-$id');
          await tester.pumpAndSettle();
        }
        expect(badge('location-sao-paulo-01'), findsOneWidget);
        expect(h.tunnel.actions, isEmpty);
      },
      setup: (h) => h.api.catalog = const [
        _paris,
        Location(
          id: 'sao-paulo-01',
          city: 'São Paulo',
          countryCode: 'BR',
          displayName: 'São Paulo',
          supportedProtocols: {VpnProtocol.wireGuard},
          p2pAllowed: true,
        ),
      ],
    );

    _locationsTest(
      'in All, a group shows the badge only when the server it selects allows P2P',
      (tester, h) async {
        await h.mount(tester, searchAll: false);
        expect(badge('country-MD'), findsOneWidget);
        expect(badge('country-FR'), findsNothing);
        // Frankfurt 01, chosen first, is not P2P.
        expect(badge('country-DE'), findsNothing);
        await _tap(tester, 'browse-country-DE');
        await tester.pumpAndSettle();
        expect(badge('city-DE-frankfurt'), findsNothing);
        await _tap(tester, 'browse-city-DE-frankfurt');
        await tester.pumpAndSettle();
        expect(badge('location-frankfurt-p2p'), findsOneWidget);
        expect(badge('location-frankfurt-01'), findsNothing);

        // The selected server is P2P: its city and country show the badge.
        await h.controller.selectLocation(_frankfurtP2p);
        await tester.pumpAndSettle();
        await _tap(tester, 'locations-back');
        await tester.pumpAndSettle();
        expect(badge('city-DE-frankfurt'), findsOneWidget);
        await _tap(tester, 'locations-back');
        await tester.pumpAndSettle();
        expect(badge('country-DE'), findsOneWidget);
        expect(badge('country-FR'), findsNothing);
      },
      setup: (h) => h.api.catalog = _p2pCatalog,
    );

    _locationsTest(
      'search forgets a browsed city that stopped offering P2P, even if it returns',
      (tester, h) async {
        await h.mount(tester, searchAll: false);
        for (final key in [
          'locations-filter-p2p',
          'browse-country-DE',
          'browse-city-DE-frankfurt',
        ]) {
          await _tap(tester, key);
          await tester.pumpAndSettle();
        }
        await tester.enterText(
          find.byKey(const ValueKey('locations-search')),
          'Chisinau',
        );
        await tester.pumpAndSettle();
        // Frankfurt still exists outside the filter. Berlin keeps Germany
        // available, so leaving search should return to its list of cities.
        h.api.catalog = [
          _frankfurt,
          _chisinau,
          const Location(
            id: 'berlin-01',
            city: 'Berlin',
            countryCode: 'DE',
            displayName: 'Berlin 01',
            supportedProtocols: {VpnProtocol.wireGuard},
            p2pAllowed: true,
          ),
        ];
        await h.controller.refreshLocations();
        await tester.pumpAndSettle();
        h.api.catalog = [...h.api.catalog, _frankfurtP2p];
        await h.controller.refreshLocations();
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('location-chisinau-01')),
          findsOneWidget,
        );
        await _tap(tester, 'locations-clear-search');
        await tester.pumpAndSettle();
        expect(find.text('P2P › Allemagne'), findsOneWidget);
        expect(
          find.byKey(const ValueKey('browse-city-DE-berlin')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('browse-city-DE-frankfurt')),
          findsOneWidget,
        );
        expect(find.byType(LocationRow), findsNothing);
        expect(h.tunnel.actions, isEmpty);
      },
      setup: (h) => h.api.catalog = _p2pCatalog,
    );

    _locationsTest(
      'without any P2P server the P2P list says so and offers every location',
      (tester, h) async {
        await h.mount(tester, searchAll: false);
        expect(find.byKey(const ValueKey('p2p-country-FR')), findsNothing);
        await _tap(tester, 'locations-filter-p2p');
        await tester.pumpAndSettle();
        expect(
          find.text('Aucun emplacement P2P pour l’instant'),
          findsOneWidget,
        );
        expect(
          find.text('Le P2P n’est autorisé sur aucun serveur pour le moment.'),
          findsOneWidget,
        );
        await _tap(tester, 'locations-empty-action');
        await tester.pumpAndSettle();
        expect(find.byKey(const ValueKey('browse-country-FR')), findsOneWidget);
      },
    );
  });

  _locationsTest(
    'a rejected duplicate catalogue preserves the exact confirmed destination',
    (tester, h) async {
      await h.mount(tester, searchAll: false);
      final previousCatalogue = h.controller.locations;
      final previousSelection = h.controller.selectedLocation;
      final client = ApiClient(transport: _DuplicateCatalogueTransport());
      h.api.catalogueLoader = client.locations;

      await h.controller.refreshLocations();
      await tester.pumpAndSettle();

      expect(h.controller.locations, same(previousCatalogue));
      expect(h.controller.selectedLocation, same(previousSelection));
      expect(h.controller.notice, isNotNull);
      expect(h.api.registeredLocations, isEmpty);
      expect(h.tunnel.actions, isEmpty);
      expect(
        find.byKey(const ValueKey('location-change-dialog')),
        findsNothing,
      );

      await _tap(tester, 'select-country-BR');
      await tester.pumpAndSettle();
      expect(find.textContaining('São Paulo'), findsOneWidget);
      expect(find.textContaining('Shared'), findsNothing);
      await _tap(tester, 'location-change-confirm');
      await tester.pumpAndSettle();

      expect(h.controller.selectedLocation, same(_saoPaulo));
      expect(h.api.registeredLocations, [_saoPaulo.id]);
      expect(h.tunnel.actions, ['permission', 'connect:${_saoPaulo.id}']);
      expect(tester.takeException(), isNull);
    },
  );

  _locationsTest('a malformed city or country never moves the chosen server', (
    tester,
    h,
  ) async {
    await h.controller.selectLocation(_frankfurt);
    h.api.catalogueLoader = ApiClient(
      transport: _CatalogueTransport([
        _row(_paris),
        {..._row(_frankfurt), 'city': '', 'country_code': 'de'},
      ]),
    ).locations;
    await h.controller.refreshLocations();
    expect(h.controller.notice, isNull);
    expect(h.controller.selectedLocation?.id, _frankfurt.id);
    await h.controller.connect();
    expect(h.api.registeredLocations, [_frankfurt.id]);
    expect(h.tunnel.actions, ['permission', 'connect:${_frankfurt.id}']);
  });

  _locationsTest('the connection card names a device location without a '
      'usable city or country', (tester, h) async {
    final semantics = tester.ensureSemantics();
    h.controller
      ..deviceList = DeviceList.fromJson({
        'limit': 2,
        'devices': [
          {
            'device_id': 'fixture-device',
            'location': {
              ..._row(_frankfurt),
              'id': 'withdrawn-01',
              'city': '',
              'country_code': null,
            },
          },
        ],
      })
      ..currentDeviceId = 'fixture-device'
      ..tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
        locationId: 'withdrawn-01',
      );
    await tester.pumpWidget(
      MaterialApp(
        locale: const Locale('fr'),
        theme: FuzeVpnTheme.light(),
        localizationsDelegates: AppLocalizationDelegates.all,
        supportedLocales: AppLocalizations.supportedLocales,
        home: Scaffold(
          body: ConnectionLocationSelector(
            controller: h.controller,
            onPressed: () {},
          ),
        ),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.text('Frankfurt 01'), findsOneWidget);
    expect(find.text('région indéterminée'), findsOneWidget);
    expect(find.text(''), findsNothing);
    expect(
      find.semantics.byValue('Frankfurt 01, région indéterminée'),
      findsOne,
    );
    semantics.dispose();
  });

  _locationsTest('a remote keeps the focus in the confirmation', (
    tester,
    h,
  ) async {
    await h.mount(tester, searchAll: false);
    final row = find.byKey(const ValueKey('select-country-BR'));
    Focus.of(
      tester.element(
        find.descendant(of: row, matching: find.byType(Text)).first,
      ),
    ).requestFocus();
    await tester.pump();
    await tester.sendKeyEvent(LogicalKeyboardKey.select);
    await tester.pumpAndSettle();
    final dialog = find.byKey(const ValueKey('location-change-dialog'));
    expect(dialog, findsOneWidget);

    bool focusedIn(Finder target) {
      final BuildContext? focused = FocusManager.instance.primaryFocus?.context;
      return focused != null &&
          find
              .ancestor(
                of: find.byElementPredicate((element) => element == focused),
                matching: target,
              )
              .evaluate()
              .isNotEmpty;
    }

    // The arrows reach the dialog's buttons, never the rows behind it.
    for (final key in [
      LogicalKeyboardKey.arrowDown,
      LogicalKeyboardKey.arrowRight,
    ]) {
      await tester.sendKeyEvent(key);
      await tester.pumpAndSettle();
      expect(focusedIn(dialog), isTrue, reason: key.keyLabel);
    }
    expect(
      focusedIn(find.byKey(const ValueKey('location-change-confirm'))),
      isTrue,
    );
    await tester.sendKeyEvent(LogicalKeyboardKey.select);
    await tester.pumpAndSettle();
    expect(dialog, findsNothing);
    expect(h.controller.selectedLocation, same(_saoPaulo));
    expect(tester.takeException(), isNull);
  });

  for (final language in ['en', 'ar']) {
    for (final stacked in [false, true]) {
      _locationsTest(
        'browse chevrons follow reading direction once ($language, stacked=$stacked)',
        (tester, h) async {
          tester.view.physicalSize = stacked
              ? const Size(320, 640)
              : const Size(900, 1400);
          tester.platformDispatcher.textScaleFactorTestValue = stacked ? 2 : 1;
          addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
          await h.mount(tester, searchAll: false, locale: Locale(language));
          final rtl = language == 'ar';
          final countryBrowse = find.byKey(const ValueKey('browse-country-DE'));
          await _ensureVisible(tester, countryBrowse);
          _expectForwardBrowseChevron(tester, countryBrowse, rtl: rtl);

          await _tap(tester, 'browse-country-DE');
          await tester.pumpAndSettle();
          final cityBrowse = find.byKey(
            const ValueKey('browse-city-DE-frankfurt'),
          );
          await _ensureVisible(tester, cityBrowse);
          _expectForwardBrowseChevron(tester, cityBrowse, rtl: rtl);
          expect(tester.takeException(), isNull);
        },
      );
    }
  }

  _locationsTest(
    'favorites read failure is distinct from saving and retry preserves saved IDs',
    (tester, h) async {
      await h.mount(tester);
      final error = find.byKey(const ValueKey('locations-favorite-load-error'));
      await _ensureVisible(tester, error);
      expect(error, findsOneWidget);
      expect(
        find.byKey(const ValueKey('locations-favorite-error')),
        findsNothing,
      );
      final favorite = find.byKey(
        const ValueKey('favorite-location-sao-paulo-01'),
      );
      await _ensureVisible(tester, favorite);
      expect(tester.widget<IconButton>(favorite).onPressed, isNull);
      h.preferences.failRead = false;
      await _tap(tester, 'locations-favorite-retry');
      await tester.pumpAndSettle();
      expect(h.controller.favoriteLocationIds, {'paris-01'});
      await _ensureVisible(tester, favorite);
      expect(tester.widget<IconButton>(favorite).onPressed, isNotNull);
      expect(h.controller.favoritesLoadFailed, isFalse);
    },
    setup: (h) {
      h.preferences.failRead = true;
      h.preferences.favorites = {'paris-01'};
    },
  );
  _locationsTest(
    'hierarchy starts with one card per country and two separate actions',
    (tester, h) async {
      await h.mount(tester, searchAll: false);
      expect(find.byType(CountryFlag), findsNWidgets(3));
      expect(find.byType(LocationRow), findsNothing);
      expect(find.text('3 pays'), findsOneWidget);
      expect(find.text('Allemagne'), findsOneWidget);
      expect(find.text('Frankfurt 01'), findsNothing);
      expect(find.byKey(const ValueKey('select-country-DE')), findsOneWidget);
      expect(find.byKey(const ValueKey('browse-country-DE')), findsOneWidget);
      expect(
        tester
            .widget<InkWell>(find.byKey(const ValueKey('select-country-FR')))
            .onTap,
        isNull,
      );
      expect(
        tester
            .widget<InkWell>(find.byKey(const ValueKey('browse-country-FR')))
            .onTap,
        isNotNull,
      );
      expect(h.api.reads, 1);
      expect(h.tunnel.actions, isEmpty);
    },
  );

  _locationsTest(
    'browsing country city and server never connects and supports visible and Android back',
    (tester, h) async {
      await h.mount(tester, searchAll: false);
      await _tap(tester, 'browse-country-DE');
      await tester.pumpAndSettle();
      expect(
        tester
            .widget<Text>(find.byKey(const ValueKey('locations-results-count')))
            .data,
        '1 ville',
      );
      expect(
        find.byKey(const ValueKey('browse-city-DE-frankfurt')),
        findsOneWidget,
      );
      expect(find.text('Tous les pays › Allemagne'), findsOneWidget);
      await _tap(tester, 'browse-city-DE-frankfurt');
      await tester.pumpAndSettle();
      expect(find.byType(LocationRow), findsNWidgets(2));
      expect(
        tester
            .widget<Text>(find.byKey(const ValueKey('locations-results-count')))
            .data,
        '2 serveurs',
      );
      expect(find.text('Frankfurt 01'), findsOneWidget);
      expect(find.text('Frankfurt 02'), findsOneWidget);
      expect(
        find.text('Tous les pays › Allemagne › Frankfurt'),
        findsOneWidget,
      );
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('browse-city-DE-frankfurt')),
        findsOneWidget,
      );
      await _tap(tester, 'locations-back');
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('browse-country-DE')), findsOneWidget);
      expect(find.byKey(const ValueKey('locations-back')), findsNothing);
      expect(h.api.reads, 1);
      expect(h.tunnel.actions, isEmpty);
      expect(h.selectedCalls, 0);
    },
  );

  for (final level in ['country', 'city']) {
    _locationsTest(
      '$level shortcut confirms the exact compatible server before connecting',
      (tester, h) async {
        await h.mount(tester, searchAll: false);
        if (level == 'city') {
          await _tap(tester, 'browse-country-DE');
          await tester.pumpAndSettle();
        }
        await _tap(
          tester,
          level == 'country' ? 'select-country-DE' : 'select-city-DE-frankfurt',
        );
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('location-change-dialog')),
          findsOneWidget,
        );
        expect(find.textContaining('Frankfurt 01'), findsOneWidget);
        expect(h.tunnel.actions, isEmpty);
        expect(h.preferences.selectedWrites, isEmpty);
        await _tap(tester, 'location-change-confirm');
        await tester.pumpAndSettle();
        expect(h.api.registeredLocations, ['frankfurt-01']);
        expect(h.tunnel.actions, ['permission', 'connect:frankfurt-01']);
        expect(h.selectedCalls, 1);
      },
    );

    _locationsTest(
      '$level shortcut cancellation leaves the connection untouched',
      (tester, h) async {
        await h.mount(tester, searchAll: false);
        if (level == 'city') {
          await _tap(tester, 'browse-country-DE');
          await tester.pumpAndSettle();
        }
        await _tap(
          tester,
          level == 'country' ? 'select-country-DE' : 'select-city-DE-frankfurt',
        );
        await tester.pumpAndSettle();
        await _tap(tester, 'location-change-cancel');
        await tester.pumpAndSettle();
        expect(h.controller.selectedLocation, _paris);
        expect(h.tunnel.actions, isEmpty);
        expect(h.selectedCalls, 0);
      },
    );
  }

  _locationsTest(
    'incompatible groups stay browsable without offering a connection',
    (tester, h) async {
      h.controller.protocolPreference = ProtocolPreference.openVpn;
      await h.mount(tester, searchAll: false);
      expect(
        tester
            .widget<InkWell>(find.byKey(const ValueKey('select-country-BR')))
            .onTap,
        isNull,
      );
      expect(find.text('Aucun serveur compatible disponible.'), findsOneWidget);
      await _tap(tester, 'browse-country-BR');
      await tester.pumpAndSettle();
      expect(
        tester
            .widget<InkWell>(
              find.byKey(const ValueKey('select-city-BR-sao paulo')),
            )
            .onTap,
        isNull,
      );
      await _tap(tester, 'browse-city-BR-sao paulo');
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('favorite-location-sao-paulo-01')),
        findsOneWidget,
      );
      expect(
        tester
            .widget<InkWell>(
              find.byKey(const ValueKey('select-location-sao-paulo-01')),
            )
            .onTap,
        isNull,
      );
      expect(find.text('Aucun serveur compatible disponible.'), findsOneWidget);
      expect(h.tunnel.actions, isEmpty);
      expect(h.api.reads, 1);
    },
  );

  _locationsTest(
    'busy connection locks group selection but not browsing or favorites',
    (tester, h) async {
      h.controller.isConnecting = true;
      await h.mount(tester, searchAll: false);
      expect(
        tester
            .widget<InkWell>(find.byKey(const ValueKey('select-country-BR')))
            .onTap,
        isNull,
      );
      await _tap(tester, 'browse-country-BR');
      await tester.pumpAndSettle();
      await _tap(tester, 'browse-city-BR-sao paulo');
      await tester.pumpAndSettle();
      await _tap(tester, 'favorite-location-sao-paulo-01');
      await tester.pumpAndSettle();
      expect(h.controller.isFavoriteLocation(_saoPaulo.id), isTrue);
      expect(h.tunnel.actions, isEmpty);
      expect(h.api.reads, 1);
    },
  );

  for (final nativeProtocol in VpnProtocol.values) {
    _locationsTest(
      'group and server compatibility follow the saved choice, not the native protocol (${nativeProtocol.name})',
      (tester, h) async {
        h.controller.protocolPreference =
            nativeProtocol == VpnProtocol.wireGuard
            ? ProtocolPreference.openVpn
            : ProtocolPreference.wireGuard;
        h.controller.tunnelState = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: nativeProtocol,
          locationId: _paris.id,
        );
        await h.mount(tester, searchAll: false);
        // São Paulo only offers WireGuard.
        final compatible = nativeProtocol != VpnProtocol.wireGuard;
        expect(
          tester
                  .widget<InkWell>(
                    find.byKey(const ValueKey('select-country-BR')),
                  )
                  .onTap !=
              null,
          compatible,
        );
        await _tap(tester, 'browse-country-BR');
        await tester.pumpAndSettle();
        expect(
          tester
                  .widget<InkWell>(
                    find.byKey(const ValueKey('select-city-BR-sao paulo')),
                  )
                  .onTap !=
              null,
          compatible,
        );
        await _tap(tester, 'browse-city-BR-sao paulo');
        await tester.pumpAndSettle();
        expect(
          tester
                  .widget<InkWell>(
                    find.byKey(const ValueKey('select-location-sao-paulo-01')),
                  )
                  .onTap !=
              null,
          compatible,
        );
        expect(h.tunnel.actions, isEmpty);
        expect(h.api.reads, 1);
      },
    );
  }

  _locationsTest(
    'global search and favorites restore the previously browsed server list',
    (tester, h) async {
      await h.controller.toggleFavoriteLocation(_saoPaulo);
      await h.mount(tester, searchAll: false);
      await _tap(tester, 'browse-country-DE');
      await tester.pumpAndSettle();
      await _tap(tester, 'browse-city-DE-frankfurt');
      await tester.pumpAndSettle();
      await tester.enterText(
        find.byKey(const ValueKey('locations-search')),
        'sao',
      );
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('location-sao-paulo-01')),
        findsOneWidget,
      );
      expect(find.byKey(const ValueKey('location-frankfurt-01')), findsNothing);
      await _tap(tester, 'locations-clear-search');
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('location-frankfurt-01')),
        findsOneWidget,
      );
      expect(find.byKey(const ValueKey('location-sao-paulo-01')), findsNothing);
      await _tap(tester, 'locations-filter-favorites');
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('location-sao-paulo-01')),
        findsOneWidget,
      );
      await _tap(tester, 'locations-filter-all');
      await tester.pumpAndSettle();
      expect(
        find.text('Tous les pays › Allemagne › Frankfurt'),
        findsOneWidget,
      );
      expect(find.byType(LocationRow), findsNWidgets(2));
      expect(h.api.reads, 1);
    },
  );

  _locationsTest(
    'catalogue removal returns from an obsolete country to countries',
    (tester, h) async {
      await h.mount(tester, searchAll: false);
      await _tap(tester, 'browse-country-DE');
      await tester.pumpAndSettle();
      await _tap(tester, 'browse-city-DE-frankfurt');
      await tester.pumpAndSettle();
      h.api.catalog = [_paris, _saoPaulo];
      await h.controller.refreshLocations();
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('browse-country-FR')), findsOneWidget);
      expect(find.byKey(const ValueKey('browse-country-DE')), findsNothing);
      expect(find.byKey(const ValueKey('locations-back')), findsNothing);
      expect(h.tunnel.actions, isEmpty);
    },
  );

  _locationsTest(
    'catalogue removal returns from an obsolete city to its surviving country',
    (tester, h) async {
      await h.mount(tester, searchAll: false);
      await _tap(tester, 'browse-country-DE');
      await tester.pumpAndSettle();
      await _tap(tester, 'browse-city-DE-frankfurt');
      await tester.pumpAndSettle();
      h.api.catalog = [
        _paris,
        const Location(
          id: 'berlin-01',
          city: 'Berlin',
          countryCode: 'DE',
          displayName: 'Berlin 01',
          supportedProtocols: {VpnProtocol.wireGuard},
        ),
      ];
      await h.controller.refreshLocations();
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('browse-city-DE-berlin')),
        findsOneWidget,
      );
      expect(find.text('Tous les pays › Allemagne'), findsOneWidget);
      expect(find.byType(LocationRow), findsNothing);
      expect(h.tunnel.actions, isEmpty);
    },
  );

  _locationsTest(
    'a group confirmation cannot connect a server removed while the dialog is open',
    (tester, h) async {
      await h.mount(tester, searchAll: false);
      await _tap(tester, 'select-country-DE');
      await tester.pumpAndSettle();
      h.api.catalog = [_paris, _saoPaulo];
      await h.controller.refreshLocations();
      await tester.pumpAndSettle();
      await _tap(tester, 'location-change-confirm');
      await tester.pumpAndSettle();
      expect(h.api.registeredLocations, isEmpty);
      expect(h.tunnel.actions, isEmpty);
      expect(h.selectedCalls, 0);
      expect(tester.takeException(), isNull);
    },
  );

  for (final language in ['fr', 'en', 'es', 'de']) {
    _locationsTest(
      'hierarchy actions remain accessible at 320dp and 200% text ($language)',
      (tester, h) async {
        tester.view.physicalSize = const Size(320, 640);
        tester.platformDispatcher.textScaleFactorTestValue = 2;
        addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
        await h.mount(tester, searchAll: false, locale: Locale(language));
        await _tap(tester, 'browse-country-DE');
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        await _tap(tester, 'browse-city-DE-frankfurt');
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        await _tap(tester, 'favorite-location-frankfurt-01');
        await tester.pumpAndSettle();
        expect(h.controller.isFavoriteLocation('frankfurt-01'), isTrue);
        await _tap(tester, 'locations-back');
        await tester.pumpAndSettle();
        await _tap(tester, 'select-city-DE-frankfurt');
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('location-change-dialog')),
          findsOneWidget,
        );
        await _tap(tester, 'location-change-cancel');
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        expect(h.tunnel.actions, isEmpty);
      },
    );
  }

  for (final size in [
    const Size(800, 1280),
    const Size(1280, 800),
    const Size(1920, 1080),
  ]) {
    _locationsTest(
      'country and city counts stay on one line at ${size.width}dp and 200% text',
      (tester, h) async {
        tester.view.physicalSize = size;
        tester.platformDispatcher.textScaleFactorTestValue = 2;
        addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
        await h.mount(tester, searchAll: false);
        final countryBrowse = find.byKey(const ValueKey('browse-country-DE'));
        await _ensureVisible(tester, countryBrowse);
        _expectSingleLineCount(tester, countryBrowse, '1 ville');
        expect(tester.takeException(), isNull);

        await _tap(tester, 'browse-country-DE');
        await tester.pumpAndSettle();
        final cityBrowse = find.byKey(
          const ValueKey('browse-city-DE-frankfurt'),
        );
        await _ensureVisible(tester, cityBrowse);
        _expectSingleLineCount(tester, cityBrowse, '2 serveurs');
        expect(tester.takeException(), isNull);

        await _tap(tester, 'browse-city-DE-frankfurt');
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('location-frankfurt-01')),
          findsOneWidget,
        );
        expect(h.tunnel.actions, isEmpty);
        expect(h.selectedCalls, 0);
        expect(tester.takeException(), isNull);
      },
    );
  }
  _locationsTest(
    'server search shows flags and localized countries without repeating the city',
    (tester, h) async {
      await h.mount(tester);
      expect(find.byType(CountryFlag), findsNWidgets(4));
      expect(find.text('Paris'), findsOneWidget);
      expect(find.text('France'), findsOneWidget);
      expect(find.text('Brésil'), findsOneWidget);
      expect(find.text('Frankfurt 01'), findsOneWidget);
      expect(find.text('Frankfurt 02'), findsOneWidget);
      final selectedLocation = find.descendant(
        of: find.byKey(const ValueKey('location-paris-01')),
        matching: find.byWidgetPredicate(
          (widget) => widget is Semantics && widget.properties.selected == true,
        ),
      );
      expect(selectedLocation, findsOneWidget);
      expect(
        tester.widget<Semantics>(selectedLocation).properties.enabled,
        isFalse,
      );
      expect(find.text('Emplacement sélectionné'), findsOneWidget);
      expect(find.textContaining('WireGuard'), findsNothing);
      expect(find.textContaining('OpenVPN'), findsNothing);
      expect(tester.takeException(), isNull);
    },
  );

  _locationsTest('search matches city country code and accents locally', (
    tester,
    h,
  ) async {
    await h.mount(tester);
    for (final query in ['  sao  ', 'BRESIL', 'SÃO BRÉSIL', 'BR']) {
      await tester.enterText(
        find.byKey(const ValueKey('locations-search')),
        query,
      );
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('location-sao-paulo-01')),
        findsOneWidget,
      );
      expect(find.byKey(const ValueKey('location-paris-01')), findsNothing);
    }
    expect(h.api.reads, 1);
    expect(h.preferences.selectedWrites, isEmpty);
    expect(h.selectedCalls, 0);
  });

  for (final entry in {
    'fr': 'Allemagne',
    'en': 'Germany',
    'es': 'Alemania',
    'de': 'Deutschland',
  }.entries) {
    _locationsTest(
      'country search uses the displayed language (${entry.key})',
      (tester, h) async {
        await h.mount(tester, locale: Locale(entry.key));
        await tester.enterText(
          find.byKey(const ValueKey('locations-search')),
          entry.value,
        );
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('location-frankfurt-01')),
          findsOneWidget,
        );
        expect(
          find.byKey(const ValueKey('location-frankfurt-02')),
          findsOneWidget,
        );
        expect(find.byKey(const ValueKey('location-paris-01')), findsNothing);
        expect(
          find.descendant(
            of: find.byType(LocationRow),
            matching: find.textContaining(entry.value),
          ),
          findsNWidgets(2),
        );
        expect(h.api.reads, 1);
      },
    );
  }

  _locationsTest('empty search has a clear action and restores the catalogue', (
    tester,
    h,
  ) async {
    await h.mount(tester);
    await tester.enterText(
      find.byKey(const ValueKey('locations-search')),
      'nowhere-fixture',
    );
    await tester.pumpAndSettle();
    expect(find.text('Aucune destination trouvée'), findsOneWidget);
    await _tap(tester, 'locations-empty-action');
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('locations-empty')), findsNothing);
    expect(
      tester
          .widget<TextField>(find.byKey(const ValueKey('locations-search')))
          .controller!
          .text,
      isEmpty,
    );
    await tester.enterText(
      find.byKey(const ValueKey('locations-search')),
      'Paris',
    );
    await tester.pumpAndSettle();
    await _tap(tester, 'locations-clear-search');
    await tester.pumpAndSettle();
    expect(find.byType(CountryFlag), findsNWidgets(3));
  });

  // On Android 16 the first keystroke puts Flutter's back callback above the
  // keyboard's, so back reaches the page while the keyboard is still shown.
  _locationsTest(
    'back with the keyboard shown only closes it and keeps the search',
    (tester, h) async {
      await h.mount(tester);
      final search = find.byKey(const ValueKey('locations-search'));
      await tester.tap(search);
      await tester.enterText(search, 'Paris');
      await tester.pumpAndSettle();
      tester.view.viewInsets = const FakeViewPadding(bottom: 300);
      addTearDown(tester.view.resetViewInsets);
      await tester.pump();
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      final field = tester.widget<TextField>(search);
      expect(field.controller!.text, 'Paris');
      expect(field.focusNode!.hasFocus, isFalse);
      expect(find.byKey(const ValueKey('location-paris-01')), findsOneWidget);
      tester.view.resetViewInsets();
      await tester.pump();
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(tester.widget<TextField>(search).controller!.text, isEmpty);
      expect(find.byType(CountryFlag), findsNWidgets(3));
    },
  );

  _locationsTest(
    'back in a focused search without keyboard clears it at once',
    (tester, h) async {
      // A hardware keyboard sets no inset: there is no keyboard to close first.
      await h.mount(tester);
      final search = find.byKey(const ValueKey('locations-search'));
      await tester.tap(search);
      await tester.enterText(search, 'Paris');
      await tester.pumpAndSettle();
      expect(tester.widget<TextField>(search).focusNode!.hasFocus, isTrue);
      await tester.binding.handlePopRoute();
      await tester.pumpAndSettle();
      expect(tester.widget<TextField>(search).controller!.text, isEmpty);
      expect(find.byType(CountryFlag), findsNWidgets(3));
    },
  );

  _locationsTest(
    'favorites filter waits for the saved list even after a read timeout',
    (tester, h) async {
      await h.mount(tester, searchAll: false);
      await _tap(tester, 'locations-filter-favorites');
      await tester.pumpAndSettle();
      final empty = find.byKey(const ValueKey('locations-empty'));
      final loading = find.byKey(const ValueKey('locations-favorites-loading'));
      final retry = find.byKey(const ValueKey('locations-favorite-retry'));
      expect(loading, findsOneWidget);
      expect(empty, findsNothing);

      await tester.enterText(
        find.byKey(const ValueKey('locations-search')),
        'Paris',
      );
      await tester.pumpAndSettle();
      expect(loading, findsOneWidget);
      expect(empty, findsNothing);
      await tester.pump(const Duration(seconds: 4));
      await tester.pumpAndSettle();
      expect(retry, findsOneWidget);
      expect(empty, findsNothing);

      h.preferences.favoriteRead!.complete({_paris.id, _saoPaulo.id});
      await tester.pumpAndSettle();
      expect(retry, findsNothing);
      expect(loading, findsNothing);
      expect(find.byKey(const ValueKey('location-paris-01')), findsOneWidget);
      expect(find.byKey(const ValueKey('location-sao-paulo-01')), findsNothing);
      await _tap(tester, 'locations-clear-search');
      await tester.pumpAndSettle();
      expect(find.byType(LocationRow), findsNWidgets(2));
    },
    setup: (h) => h.preferences.favoriteRead = Completer<Set<String>>(),
  );

  _locationsTest(
    '500 missing favorites allow one explicit removal before adding another',
    (tester, h) async {
      await h.mount(tester);
      final add = find.byKey(const ValueKey('favorite-location-paris-01'));
      expect(find.textContaining('500 / 500'), findsOneWidget);
      expect(tester.widget<IconButton>(add).onPressed, isNull);
      await h.controller.toggleFavoriteLocation(_paris);
      expect(h.controller.favoritesSaveFailed, isFalse);
      expect(h.preferences.favorites, hasLength(500));

      await _tap(tester, 'locations-unavailable-favorites');
      await tester.pumpAndSettle();
      expect(find.text('gone-0'), findsOneWidget);
      expect(find.text('gone-99'), findsNothing); // Built as the list scrolls.
      await _tap(tester, 'remove-unavailable-favorite-gone-0');
      await tester.pumpAndSettle();
      expect(h.preferences.favorites, hasLength(499));
      expect(h.preferences.favorites, isNot(contains('gone-0')));
      expect(find.textContaining('500 / 500'), findsNothing);
      await _tap(tester, 'favorite-location-paris-01');
      await tester.pumpAndSettle();
      expect(h.preferences.favorites, hasLength(500));
      expect(h.preferences.favorites, contains(_paris.id));
      expect(tester.widget<IconButton>(add).onPressed, isNotNull);
      expect(h.tunnel.actions, isEmpty);
      expect(h.preferences.selectedWrites, isEmpty);
    },
    setup: (h) =>
        h.preferences.favorites = {for (var i = 0; i < 500; ++i) 'gone-$i'},
  );

  _locationsTest(
    'a filter hides available favorites without making them removable as absent',
    (tester, h) async {
      await h.mount(tester, searchAll: false);
      await _tap(tester, 'locations-filter-favorites');
      await tester.enterText(
        find.byKey(const ValueKey('locations-search')),
        'Allemagne',
      );
      await tester.pumpAndSettle();
      await _tap(tester, 'locations-unavailable-favorites');
      await tester.pumpAndSettle();
      expect(find.text(_paris.id), findsOneWidget);
      expect(find.text(_saoPaulo.id), findsNothing);

      // The listed server comes back before the user presses the star.
      h.api.catalog = _catalog;
      await h.controller.refreshLocations();
      await tester.pumpAndSettle();
      await _tap(tester, 'remove-unavailable-favorite-paris-01');
      await tester.pumpAndSettle();
      expect(h.preferences.favorites, {_paris.id, _saoPaulo.id});
      expect(h.controller.unavailableFavoriteIds, isEmpty);
      expect(
        find.byKey(const ValueKey('locations-unavailable-favorites')),
        findsNothing,
      );
    },
    setup: (h) {
      h.preferences.favorites = {_paris.id, _saoPaulo.id};
      h.api.catalog = [_saoPaulo, _frankfurt];
    },
  );

  _locationsTest(
    'a failed removal of an unavailable favorite restores its identifier',
    (tester, h) async {
      await h.mount(tester, searchAll: false);
      await _tap(tester, 'locations-filter-favorites');
      await tester.pumpAndSettle();
      expect(find.text('Vos favoris, à portée de main'), findsNothing);
      await _tap(tester, 'locations-unavailable-favorites');
      await tester.pumpAndSettle();
      await _tap(tester, 'remove-unavailable-favorite-gone');
      await tester.pumpAndSettle();
      expect(h.controller.unavailableFavoriteIds, ['gone']);
      expect(h.preferences.favorites, {'gone'});
      expect(
        find.byKey(const ValueKey('locations-favorite-error')),
        findsOneWidget,
      );
    },
    setup: (h) {
      h.preferences.favorites = {'gone'};
      h.preferences.failWrite = true;
    },
  );

  _locationsTest(
    'favorites filter adds removes and explains the empty state without selecting',
    (tester, h) async {
      await h.mount(tester);
      await _tap(tester, 'favorite-location-sao-paulo-01');
      await tester.pumpAndSettle();
      expect(h.controller.favoriteLocationIds, {'sao-paulo-01'});
      expect(h.preferences.favorites, {'sao-paulo-01'});
      expect(h.controller.selectedLocation, same(_paris));
      expect(h.selectedCalls, 0);
      await _tap(tester, 'locations-clear-search');
      await _tap(tester, 'locations-filter-favorites');
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('location-sao-paulo-01')),
        findsOneWidget,
      );
      expect(find.byKey(const ValueKey('location-paris-01')), findsNothing);
      await _tap(tester, 'favorite-location-sao-paulo-01');
      await tester.pumpAndSettle();
      expect(find.text('Vos favoris, à portée de main'), findsOneWidget);
      await _tap(tester, 'locations-empty-action');
      await tester.pumpAndSettle();
      expect(find.byType(CountryFlag), findsNWidgets(3));
      expect(h.preferences.selectedWrites, isEmpty);
      expect(h.tunnel.unexpectedCalls, 0);
    },
  );

  _locationsTest(
    'saved favorites are restored and search combines with the favorites filter',
    (tester, h) async {
      await h.mount(tester);
      await _tap(tester, 'locations-filter-favorites');
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('location-sao-paulo-01')),
        findsOneWidget,
      );
      expect(find.byKey(const ValueKey('location-paris-01')), findsOneWidget);
      expect(find.byKey(const ValueKey('location-frankfurt-01')), findsNothing);
      await tester.enterText(
        find.byKey(const ValueKey('locations-search')),
        'France',
      );
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('location-sao-paulo-01')), findsNothing);
      expect(find.byKey(const ValueKey('location-paris-01')), findsOneWidget);
    },
    setup: (h) => h.preferences.favorites = {'paris-01', 'sao-paulo-01'},
  );

  for (final phase in [
    VpnRuntimePhase.authorizing,
    VpnRuntimePhase.preparing,
    VpnRuntimePhase.connecting,
    VpnRuntimePhase.disconnecting,
  ]) {
    _locationsTest(
      'favorites stay available while selection is locked (${phase.name})',
      (tester, h) async {
        h.controller.tunnelState = VpnRuntimeState(phase: phase);
        await h.mount(tester);
        final selection = find.byKey(
          const ValueKey('select-location-sao-paulo-01'),
        );
        expect(tester.widget<InkWell>(selection).onTap, isNull);
        final favorite = find.byKey(
          const ValueKey('favorite-location-sao-paulo-01'),
        );
        expect(tester.widget<IconButton>(favorite).onPressed, isNotNull);
        await _tap(tester, 'favorite-location-sao-paulo-01');
        await tester.pumpAndSettle();
        expect(h.preferences.favorites, {'sao-paulo-01'});
        expect(h.controller.selectedLocation, same(_paris));
        expect(h.controller.tunnelState.phase, phase);
        expect(h.selectedCalls, 0);
        expect(h.tunnel.unexpectedCalls, 0);
      },
    );
  }

  _locationsTest(
    'another idle location connects only after confirmation and returns immediately',
    (tester, h) async {
      await h.mount(tester);
      await _tap(tester, 'select-location-sao-paulo-01');
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('location-change-dialog')),
        findsOneWidget,
      );
      expect(h.controller.selectedLocation, same(_paris));
      expect(h.selectedCalls, 0);
      expect(h.tunnel.actions, isEmpty);
      final permission = Completer<bool>();
      h.tunnel.permissionGate = permission.future;
      await _tap(tester, 'location-change-confirm');
      await tester.pump();
      expect(h.selectedCalls, 1);
      expect(h.controller.isChangingLocation, isTrue);
      expect(h.tunnel.actions, ['permission']);
      permission.complete(true);
      await tester.pumpAndSettle();
      expect(h.controller.selectedLocation, same(_saoPaulo));
      expect(h.preferences.selectedWrites, ['sao-paulo-01']);
      expect(h.selectedCalls, 1);
      expect(h.tunnel.actions, ['permission', 'connect:sao-paulo-01']);
      expect(h.tunnel.unexpectedCalls, 0);
    },
  );

  _locationsTest(
    'a failed selection write keeps the choice and navigates with an explanatory notice',
    (tester, h) async {
      await h.mount(tester);
      h.preferences.failSelectedWrite = true;
      await _tap(tester, 'select-location-sao-paulo-01');
      await tester.pumpAndSettle();
      await _tap(tester, 'location-change-confirm');
      // Asked again after each pause of a refusal that lasts.
      await tester.pump(const Duration(seconds: 2));
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
      expect(h.controller.selectedLocation, same(_saoPaulo));
      expect(h.preferences.selectedWrites, List.filled(4, 'sao-paulo-01'));
      expect(h.selectedCalls, 1);
      expect(h.controller.notice?.messageKey, 'notice.preferenceSave.message');
      expect(
        tester.widget<NoticeCard>(find.byType(NoticeCard)).notice,
        same(h.controller.notice),
      );
      expect(h.tunnel.unexpectedCalls, 0);
    },
  );

  for (final (code, status, title) in [
    ('server_full', 409, 'Serveur complet'),
    ('capacity_unavailable', 503, 'Emplacement temporairement indisponible'),
  ]) {
    _locationsTest(
      '$code during a confirmed change hides the target and keeps its favorite for a later refresh',
      (tester, h) async {
        const connected = VpnRuntimeState(
          phase: VpnRuntimePhase.connected,
          protocol: VpnProtocol.wireGuard,
          locationId: 'paris-01',
        );
        h.controller.tunnelState = connected;
        h.tunnel.observed = connected;
        await h.mount(tester);
        expect(h.api.reads, 1);
        await _tap(tester, 'select-location-sao-paulo-01');
        await tester.pumpAndSettle();
        expect(
          find.byKey(const ValueKey('location-change-dialog')),
          findsOneWidget,
        );
        expect(h.api.registeredLocations, isEmpty);
        expect(h.tunnel.actions, isEmpty);

        // Capacity changes after the pre-connection catalogue was read.
        h.api.catalogAfterRegistration = [_paris, _frankfurt, _frankfurtTwo];
        h.api.registrationFailure = ApiException(
          statusCode: status,
          errorCode: code,
        );
        await _tap(tester, 'location-change-confirm');
        await tester.pumpAndSettle();

        expect(h.selectedCalls, 1);
        expect(h.api.registeredLocations, ['sao-paulo-01']);
        expect(h.tunnel.actions, ['disconnect', 'permission']);
        expect(h.controller.isConnected, isFalse);
        // Initialization, pre-connection capabilities, then one recovery read.
        expect(h.api.reads, 3);
        expect(h.controller.notice?.arguments['code'], code);
        expect(find.text(title), findsOneWidget);
        expect(
          find.byKey(const ValueKey('location-sao-paulo-01')),
          findsNothing,
        );
        expect(find.byType(LocationRow), findsNWidgets(3));
        expect(h.preferences.favorites, {'sao-paulo-01'});

        await _tap(tester, 'locations-filter-favorites');
        await tester.pumpAndSettle();
        expect(find.byType(LocationRow), findsNothing);
        expect(
          find.byKey(const ValueKey('location-sao-paulo-01')),
          findsNothing,
        );
        expect(h.controller.isFavoriteLocation('sao-paulo-01'), isTrue);

        // A later user refresh can make the saved favorite available again.
        h.api.catalog = _catalog;
        await tester.drag(find.byType(ListView), const Offset(0, 450));
        await tester.pumpAndSettle();
        expect(h.api.reads, 4);
        expect(
          tester
              .widget<ChoiceChip>(
                find.byKey(const ValueKey('locations-filter-favorites')),
              )
              .selected,
          isTrue,
        );
        expect(
          find.byKey(const ValueKey('location-sao-paulo-01')),
          findsOneWidget,
        );
        expect(find.byType(LocationRow), findsOneWidget);
        expect(h.preferences.favorites, {'sao-paulo-01'});
        expect(h.api.registeredLocations, ['sao-paulo-01']);
        expect(h.tunnel.actions, ['disconnect', 'permission']);
        expect(h.tunnel.unexpectedCalls, 0);
        expect(tester.takeException(), isNull);
      },
      setup: (h) => h.preferences.favorites = {'sao-paulo-01'},
    );
  }

  _locationsTest(
    'cancelling a connected change leaves the tunnel location and account untouched',
    (tester, h) async {
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
      );
      await h.mount(tester);
      await _tap(tester, 'select-location-sao-paulo-01');
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('location-change-dialog')),
        findsOneWidget,
      );
      expect(find.textContaining('se déconnecter'), findsOneWidget);
      expect(h.tunnel.actions, isEmpty);
      await _tap(tester, 'location-change-cancel');
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('location-change-dialog')),
        findsNothing,
      );
      expect(h.controller.selectedLocation, same(_paris));
      expect(h.controller.isConnected, isTrue);
      expect(h.controller.profile?.userId, _profile.userId);
      expect(h.preferences.selectedWrites, isEmpty);
      expect(h.tunnel.actions, isEmpty);
      expect(h.selectedCalls, 0);
    },
  );

  _locationsTest(
    'confirming a connected change stops first and opens progress before reconnecting',
    (tester, h) async {
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
      );
      await h.mount(tester);
      final stopped = Completer<void>();
      h.tunnel.disconnectGate = stopped.future;
      await _tap(tester, 'select-location-sao-paulo-01');
      await tester.pumpAndSettle();
      await _tap(tester, 'location-change-confirm');
      await tester.pump();
      expect(h.selectedCalls, 1);
      expect(h.tunnel.actions, ['disconnect']);
      expect(h.controller.isChangingLocation, isTrue);
      expect(h.controller.tunnelState.phase, VpnRuntimePhase.disconnecting);
      await tester.pump(const Duration(milliseconds: 400));
      expect(
        tester
            .widget<InkWell>(
              find.byKey(const ValueKey('select-location-frankfurt-01')),
            )
            .onTap,
        isNull,
      );
      stopped.complete();
      await tester.pumpAndSettle();
      expect(h.tunnel.actions, [
        'disconnect',
        'permission',
        'connect:sao-paulo-01',
      ]);
      expect(h.controller.selectedLocation, same(_saoPaulo));
      expect(h.controller.isConnected, isTrue);
      expect(h.selectedCalls, 1);
    },
  );

  _locationsTest(
    'restored local choice different from the native location still asks before switching',
    (tester, h) async {
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.wireGuard,
        locationId: 'frankfurt-01',
      );
      await h.mount(tester);
      expect(
        tester
            .widget<InkWell>(
              find.byKey(const ValueKey('select-location-frankfurt-01')),
            )
            .onTap,
        isNull,
      );
      await _tap(tester, 'select-location-paris-01');
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('location-change-dialog')),
        findsOneWidget,
      );
      expect(h.tunnel.actions, isEmpty);
      await _tap(tester, 'location-change-confirm');
      await tester.pumpAndSettle();
      expect(h.tunnel.actions, [
        'disconnect',
        'permission',
        'connect:paris-01',
      ]);
      expect(h.selectedCalls, 1);
    },
  );

  _locationsTest(
    'same location and favorites do not open a confirmation or connect',
    (tester, h) async {
      h.controller.tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
      );
      await h.mount(tester);
      expect(
        tester
            .widget<InkWell>(
              find.byKey(const ValueKey('select-location-paris-01')),
            )
            .onTap,
        isNull,
      );
      await _tap(tester, 'favorite-location-sao-paulo-01');
      await tester.pumpAndSettle();
      expect(h.controller.isFavoriteLocation('sao-paulo-01'), isTrue);
      expect(
        find.byKey(const ValueKey('location-change-dialog')),
        findsNothing,
      );
      expect(h.tunnel.actions, isEmpty);
      expect(h.selectedCalls, 0);
    },
  );

  // The location shown is not the one saved: storage could not read that one,
  // or could not write this one. Choosing it keeps it, and moves nothing.
  for (final unsaved in ['unread', 'not written', 'saved']) {
    for (final row in ['location-paris-01', 'country-FR']) {
      _locationsTest(
        'touching the location shown keeps it ($unsaved, $row)',
        (tester, h) async {
          if (unsaved == 'not written') {
            h.preferences.failSelectedWrite = true;
            final choosing = h.controller.selectLocation(_paris);
            await tester.pump(const Duration(seconds: 2));
            await choosing;
            h.preferences.failSelectedWrite = false;
          }
          expect(h.controller.notice?.messageKey, switch (unsaved) {
            'unread' => 'notice.choicesUnread.message',
            'not written' => 'notice.preferenceSave.message',
            _ => null,
          });
          h.preferences
            ..selectedReadFailure = null
            ..selectedWrites.clear();
          await h.mount(tester, searchAll: row.startsWith('location'));
          final select = find.byKey(ValueKey('select-$row'));
          await _ensureVisible(tester, select);
          expect(
            tester.widget<InkWell>(select).onTap,
            unsaved == 'saved' ? isNull : isNotNull,
          );
          await tester.tap(select);
          await tester.pumpAndSettle();

          expect(
            find.byKey(const ValueKey('location-change-dialog')),
            findsNothing,
          );
          expect(h.preferences.selectedWrites, [
            if (unsaved != 'saved') _paris.id,
          ]);
          expect(h.selectedCalls, unsaved == 'saved' ? 0 : 1);
          expect(h.controller.selectedLocation?.id, _paris.id);
          expect(h.controller.notice, isNull);
          expect(h.tunnel.actions, isEmpty);
          // Known now: the same row has nothing left to keep.
          expect(tester.widget<InkWell>(select).onTap, isNull);
        },
        setup: (h) {
          if (unsaved == 'unread') {
            h.preferences.selectedReadFailure = const NativeVpnException(
              'secure_storage_read_failed',
            );
          }
        },
      );
    }
  }

  _locationsTest('double row and confirm callbacks start only one change', (
    tester,
    h,
  ) async {
    await h.mount(tester);
    final tap = tester
        .widget<InkWell>(
          find.byKey(const ValueKey('select-location-sao-paulo-01')),
        )
        .onTap!;
    tap();
    tap();
    await tester.pumpAndSettle();
    expect(
      find.byKey(const ValueKey('location-change-dialog')),
      findsOneWidget,
    );
    final confirm = tester
        .widget<FilledButton>(
          find.byKey(const ValueKey('location-change-confirm')),
        )
        .onPressed!;
    confirm();
    confirm();
    await tester.pumpAndSettle();
    expect(h.selectedCalls, 1);
    expect(h.tunnel.actions, ['permission', 'connect:sao-paulo-01']);
    expect(tester.takeException(), isNull);
  });

  for (final changed in [
    'account',
    'selection',
    'device',
    'protocol',
    'native-location',
    'busy',
  ]) {
    _locationsTest('confirmation is ignored when $changed changes while open', (
      tester,
      h,
    ) async {
      await h.mount(tester);
      await _tap(tester, 'select-location-sao-paulo-01');
      await tester.pumpAndSettle();
      switch (changed) {
        case 'account':
          h.controller.profile = const UserProfile(
            userId: 'other-fixture',
            email: 'other@example.test',
            firstName: '',
            lastName: '',
            phone: '',
            addressLine1: '',
            addressLine2: '',
            postalCode: '',
            city: '',
            countryCode: 'FR',
          );
        case 'selection':
          h.controller.selectedLocation = _frankfurt;
        case 'device':
          h.controller.currentDeviceId = 'other-device';
        case 'protocol':
          h.controller.protocolPreference = ProtocolPreference.openVpn;
        case 'native-location':
          h.controller.tunnelState = const VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: VpnProtocol.wireGuard,
            locationId: 'frankfurt-01',
          );
        case 'busy':
          h.controller.isConnecting = true;
      }
      await _tap(tester, 'location-change-confirm');
      await tester.pumpAndSettle();
      expect(h.selectedCalls, 0);
      expect(h.tunnel.actions, isEmpty);
      expect(h.preferences.selectedWrites, isEmpty);
      expect(tester.takeException(), isNull);
    });
  }

  // A change follows the saved choice, whatever protocol the running tunnel
  // has: a tile replays an older profile, and Automatic falls back.
  for (final (running, choice, open, refused) in const [
    (
      VpnProtocol.amneziaWg,
      ProtocolPreference.automatic,
      'sao-paulo-01',
      'frankfurt-02',
    ),
    (
      VpnProtocol.openVpn,
      ProtocolPreference.wireGuard,
      'sao-paulo-01',
      'frankfurt-02',
    ),
    (
      VpnProtocol.wireGuard,
      ProtocolPreference.openVpn,
      'frankfurt-02',
      'sao-paulo-01',
    ),
  ]) {
    _locationsTest(
      'under a ${running.name} tunnel, the servers offered are those of the '
      'saved choice (${choice.name})',
      (tester, h) async {
        h.controller
          ..protocolPreference = choice
          ..tunnelState = VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: running,
            locationId: 'paris-01',
          );
        await h.mount(tester);
        InkWell row(String id) =>
            tester.widget<InkWell>(find.byKey(ValueKey('select-location-$id')));
        await _ensureVisible(
          tester,
          find.byKey(ValueKey('select-location-$refused')),
        );
        expect(row(refused).onTap, isNull);
        expect(
          find.descendant(
            of: find.byKey(ValueKey('location-$refused')),
            matching: find.text('Aucun serveur compatible disponible.'),
          ),
          findsOneWidget,
        );
        await _ensureVisible(
          tester,
          find.byKey(ValueKey('select-location-$open')),
        );
        expect(row(open).onTap, isNotNull);
        await _tap(tester, 'select-location-$open');
        await tester.pumpAndSettle();
        await _tap(tester, 'location-change-confirm');
        await tester.pumpAndSettle();
        expect(h.controller.selectedLocation?.id, open);
        expect(
          h.controller.notice?.arguments['code'],
          isNot('protocol_unavailable_at_location'),
        );
        expect(h.tunnel.actions.first, 'disconnect');
      },
    );
  }

  _locationsTest('a country shortcut picks the server its change can use', (
    tester,
    h,
  ) async {
    h.controller
      ..protocolPreference = ProtocolPreference.wireGuard
      ..tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.openVpn,
        locationId: 'paris-01',
      );
    await h.mount(tester, searchAll: false);
    // Frankfurt 02 only offers the OpenVPN of the running tunnel.
    await _tap(tester, 'select-country-DE');
    await tester.pumpAndSettle();
    expect(find.textContaining('Frankfurt 01'), findsOneWidget);
    await _tap(tester, 'location-change-cancel');
    await tester.pumpAndSettle();
    expect(
      tester
          .widget<InkWell>(find.byKey(const ValueKey('select-country-BR')))
          .onTap,
      isNotNull,
    );
  });

  _locationsTest('the server a tunnel runs on is never shown as incompatible', (
    tester,
    h,
  ) async {
    h.controller
      ..protocolPreference = ProtocolPreference.wireGuard
      ..tunnelState = const VpnRuntimeState(
        phase: VpnRuntimePhase.connected,
        protocol: VpnProtocol.openVpn,
        locationId: 'frankfurt-02',
      );
    await h.mount(tester);
    final row = find.byKey(const ValueKey('location-frankfurt-02'));
    await _ensureVisible(tester, row);
    expect(
      find.descendant(of: row, matching: find.text('Emplacement sélectionné')),
      findsOneWidget,
    );
    expect(
      find.descendant(
        of: row,
        matching: find.text('Aucun serveur compatible disponible.'),
      ),
      findsNothing,
    );
  });

  _locationsTest('an unconfirmed stop needs consent before moving', (
    tester,
    h,
  ) async {
    await h.mount(tester);
    await _tap(tester, 'select-location-sao-paulo-01');
    await tester.pumpAndSettle();
    expect(
      find.text('Le VPN va tenter une connexion à São Paulo.'),
      findsOneWidget,
    );
    h.tunnel.observed = VpnRuntimeState.fromWire(const {
      'status': 'error',
      'protocol': 'wireguard',
      'location_id': 'paris-01',
      'message_code': 'wireguard_stop_timeout',
    });
    h.tunnel.events.add(h.tunnel.observed);
    await tester.pumpAndSettle();
    await _tap(tester, 'location-change-confirm');
    await tester.pumpAndSettle();
    expect(h.tunnel.actions, isEmpty);
    expect(
      find.text(
        'Le VPN va se déconnecter, puis tenter une connexion à São Paulo.',
      ),
      findsOneWidget,
    );
    await _tap(tester, 'location-change-cancel');
    await tester.pumpAndSettle();
    expect(h.tunnel.actions, isEmpty);
  });

  // The tile, Android or another screen acted while the question was open:
  // what was agreed to is no longer what would happen.
  for (final (what, before, after, asked) in [
    ('appeared', null, ('paris-01', VpnProtocol.wireGuard, 1), true),
    (
      'was replaced',
      ('paris-01', VpnProtocol.wireGuard, 1),
      ('paris-01', VpnProtocol.wireGuard, 2),
      true,
    ),
    (
      'changed protocol',
      ('paris-01', VpnProtocol.wireGuard, 1),
      ('paris-01', VpnProtocol.openVpn, 1),
      true,
    ),
    (
      'moved',
      ('paris-01', VpnProtocol.wireGuard, 1),
      ('frankfurt-01', VpnProtocol.wireGuard, 1),
      true,
    ),
    ('stopped', ('paris-01', VpnProtocol.wireGuard, 1), null, true),
    (
      'stayed the same',
      ('paris-01', VpnProtocol.wireGuard, 1),
      ('paris-01', VpnProtocol.wireGuard, 1),
      false,
    ),
  ]) {
    VpnRuntimeState state((String, VpnProtocol, int)? tunnel) => tunnel == null
        ? const VpnRuntimeState(phase: VpnRuntimePhase.idle)
        : VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
            protocol: tunnel.$2,
            locationId: tunnel.$1,
            connectedAt: DateTime.utc(2026, 12, 22, tunnel.$3),
          );
    _locationsTest('a confirmation is asked again when the tunnel $what '
        'meanwhile: $asked', (tester, h) async {
      const idle = 'Le VPN va tenter une connexion à São Paulo.';
      const active =
          'Le VPN va se déconnecter, puis tenter une connexion à São Paulo.';
      final dialog = find.byKey(const ValueKey('location-change-dialog'));
      void run((String, VpnProtocol, int)? tunnel) {
        h.tunnel.observed = state(tunnel);
        h.tunnel.events.add(h.tunnel.observed);
      }

      run(before);
      await h.mount(tester);
      await _tap(tester, 'select-location-sao-paulo-01');
      await tester.pumpAndSettle();
      expect(find.text(before == null ? idle : active), findsOneWidget);
      run(after);
      await tester.pumpAndSettle();
      await _tap(tester, 'location-change-confirm');
      await tester.pumpAndSettle();
      final change = [
        if (after != null) 'disconnect',
        'permission',
        'connect:sao-paulo-01',
      ];
      if (!asked) {
        expect(dialog, findsNothing);
        expect(h.tunnel.actions, change);
        return;
      }
      expect(h.tunnel.actions, isEmpty);
      expect(h.selectedCalls, 0);
      expect(dialog, findsOneWidget);
      expect(find.text(after == null ? idle : active), findsOneWidget);
      // Answered for the tunnel it now names.
      await _tap(tester, 'location-change-confirm');
      await tester.pumpAndSettle();
      expect(h.tunnel.actions, change);
      expect(h.selectedCalls, 1);
    });
  }

  _locationsTest('a tunnel that reached the chosen server meanwhile leaves '
      'nothing to confirm', (tester, h) async {
    await h.mount(tester);
    await _tap(tester, 'select-location-sao-paulo-01');
    await tester.pumpAndSettle();
    h.tunnel.observed = const VpnRuntimeState(
      phase: VpnRuntimePhase.connected,
      protocol: VpnProtocol.wireGuard,
      locationId: 'sao-paulo-01',
    );
    h.tunnel.events.add(h.tunnel.observed);
    await tester.pumpAndSettle();
    await _tap(tester, 'location-change-confirm');
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('location-change-dialog')), findsNothing);
    expect(h.tunnel.actions, isEmpty);
  });

  for (final accepted in [false, true]) {
    _locationsTest('a server that lost P2P while its choice was confirmed says '
        'so before it connects (accepted=$accepted)', (tester, h) async {
      const withdrawn = 'Le P2P n’est plus autorisé sur Chisinau 01.';
      await h.mount(tester, searchAll: false);
      await _tap(tester, 'locations-filter-p2p');
      await tester.pumpAndSettle();
      await _tap(tester, 'select-country-MD');
      await tester.pumpAndSettle();
      expect(find.textContaining(withdrawn), findsNothing);
      h.api.catalog = const [
        _paris,
        Location(
          id: 'chisinau-01',
          city: 'Chisinau',
          countryCode: 'MD',
          displayName: 'Chisinau 01',
          supportedProtocols: {VpnProtocol.wireGuard, VpnProtocol.openVpn},
        ),
      ];
      await h.controller.refreshLocations();
      await tester.pumpAndSettle();
      await _tap(tester, 'location-change-confirm');
      await tester.pumpAndSettle();
      expect(h.tunnel.actions, isEmpty);
      expect(h.api.registeredLocations, isEmpty);
      expect(h.controller.selectedLocation?.id, 'paris-01');
      expect(find.textContaining(withdrawn), findsOneWidget);
      await _tap(
        tester,
        accepted ? 'location-change-confirm' : 'location-change-cancel',
      );
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('location-change-dialog')),
        findsNothing,
      );
      expect(
        h.controller.selectedLocation?.id,
        accepted ? 'chisinau-01' : 'paris-01',
      );
      expect(
        h.tunnel.actions,
        accepted ? ['permission', 'connect:chisinau-01'] : isEmpty,
      );
    }, setup: (h) => h.api.catalog = _p2pCatalog);
  }

  _locationsTest(
    'old dialog cannot use a replacement session even for the same account and token',
    (tester, h) async {
      await h.mount(tester);
      await _tap(tester, 'select-location-sao-paulo-01');
      await tester.pumpAndSettle();
      final previousSession = h.controller.locationChangeSessionIdentity;
      await h.controller.signOut();
      await h.controller.signIn(
        email: 'fixture@example.test',
        password: 'fixture-password',
      );
      expect(
        h.controller.locationChangeSessionIdentity,
        isNot(same(previousSession)),
      );
      expect(h.controller.profile?.userId, _profile.userId);
      expect(h.controller.token, 'fixture-token');
      h.tunnel.actions.clear();
      await _tap(tester, 'location-change-confirm');
      await tester.pumpAndSettle();
      expect(h.selectedCalls, 0);
      expect(h.tunnel.actions, isEmpty);
      expect(h.controller.selectedLocation, same(_paris));
    },
  );

  for (final nativeConnected in [false, true]) {
    _locationsTest(
      nativeConnected
          ? 'native-connected stop cancels location preparation without restarting'
          : 'location preparation can be cancelled before its preference write completes',
      (tester, h) async {
        await h.mount(tester, primaryOnly: true);
        final saved = Completer<void>();
        h.preferences.selectedGate = saved.future;
        final change = h.controller.changeLocationAndConnect(_saoPaulo);
        await tester.pump();
        expect(h.controller.isChangingLocation, isTrue);
        expect(h.controller.isConnecting, isFalse);
        expect(h.controller.tunnelState.phase, VpnRuntimePhase.idle);
        expect(find.text('Annuler'), findsOneWidget);
        expect(
          tester.widget<FilledButton>(find.byType(FilledButton)).onPressed,
          isNotNull,
        );
        if (nativeConnected) {
          h.controller.tunnelState = const VpnRuntimeState(
            phase: VpnRuntimePhase.connected,
          );
          h.controller.notifyListeners();
          await tester.pump();
        }
        final action = find.widgetWithText(
          FilledButton,
          nativeConnected ? 'Se déconnecter' : 'Annuler',
        );
        expect(tester.widget<FilledButton>(action).onPressed, isNotNull);
        final stopped = Completer<void>();
        h.tunnel.disconnectGate = stopped.future;
        await tester.tap(action);
        await tester.pump();
        expect(h.controller.isDisconnecting, isTrue);
        expect(h.controller.isConnecting, isFalse);
        expect(h.tunnel.actions, ['disconnect']);
        expect(
          tester.widget<FilledButton>(find.byType(FilledButton)).onPressed,
          isNull,
        );
        await h.controller.connect();
        expect(h.tunnel.actions, ['disconnect']);
        expect(h.api.registeredLocations, isEmpty);
        stopped.complete();
        await tester.pump();
        saved.complete();
        await change;
        await tester.pumpAndSettle();
        expect(h.controller.isChangingLocation, isFalse);
        expect(h.controller.isDisconnecting, isFalse);
        expect(h.controller.tunnelState.phase, VpnRuntimePhase.idle);
        expect(h.tunnel.actions, ['disconnect']);
        expect(h.api.registeredLocations, isEmpty);
        expect(h.tunnel.unexpectedCalls, 0);
        expect(tester.takeException(), isNull);
      },
    );
  }

  _locationsTest(
    'closing the page during confirmation cannot start a connection',
    (tester, h) async {
      await h.mount(tester);
      await _tap(tester, 'select-location-sao-paulo-01');
      await tester.pumpAndSettle();
      await tester.pumpWidget(const SizedBox.shrink());
      await tester.pumpAndSettle();
      expect(h.tunnel.actions, isEmpty);
      expect(h.selectedCalls, 0);
      expect(tester.takeException(), isNull);
    },
  );

  _locationsTest(
    'pending favorite writes cannot double tap and failed writes explain the rollback',
    (tester, h) async {
      await h.mount(tester);
      final gate = Completer<void>();
      h.preferences.writeGate = gate.future;
      await _tap(tester, 'favorite-location-sao-paulo-01');
      await tester.pump();
      expect(h.controller.favoritesSaving, isTrue);
      expect(
        tester
            .widget<IconButton>(
              find.byKey(const ValueKey('favorite-location-sao-paulo-01')),
            )
            .onPressed,
        isNull,
      );
      h.preferences.failWrite = true;
      gate.complete();
      // Asked again after each pause of a refusal that lasts.
      await tester.pump(const Duration(seconds: 2));
      await tester.pumpAndSettle();
      expect(h.controller.isFavoriteLocation('sao-paulo-01'), isFalse);
      expect(
        find.byKey(const ValueKey('locations-favorite-error')),
        findsOneWidget,
      );
      expect(
        tester
            .widget<IconButton>(
              find.byKey(const ValueKey('favorite-location-sao-paulo-01')),
            )
            .onPressed,
        isNotNull,
      );
      h.preferences.failWrite = false;
      await _tap(tester, 'favorite-location-sao-paulo-01');
      await tester.pumpAndSettle();
      expect(h.controller.isFavoriteLocation('sao-paulo-01'), isTrue);
      expect(
        find.byKey(const ValueKey('locations-favorite-error')),
        findsNothing,
      );
    },
  );

  _locationsTest(
    'recovery samples reuse hidden search results until the catalogue changes',
    (tester, h) async {
      await h.mount(tester);
      final search = find.byKey(const ValueKey('locations-search'));
      await tester.enterText(search, 'frankfurt');
      h.tunnel.observed = const VpnRuntimeState(
        phase: VpnRuntimePhase.connecting,
        protocol: VpnProtocol.wireGuard,
        messageCode: 'wireguard_recovering',
        locationId: 'paris-01',
      );
      h.tunnel.events.add(h.tunnel.observed);
      await tester.pumpAndSettle();
      await h.mount(tester, isActive: false);
      final first = find.byKey(const ValueKey('location-frankfurt-01'));
      final row = tester.widget<LocationRow>(first);
      for (var i = 0; i < 3; i++) {
        h.tunnel.events.add(h.tunnel.observed);
        await tester.pumpAndSettle();
        expect(tester.widget<LocationRow>(first), same(row));
      }
      h.api.catalog = [_paris, _frankfurtTwo];
      await h.controller.refreshLocations();
      await h.mount(tester);
      expect(tester.widget<TextField>(search).controller!.text, 'frankfurt');
      expect(first, findsNothing);
      expect(
        find.byKey(const ValueKey('location-frankfurt-02')),
        findsOneWidget,
      );
    },
  );

  _locationsTest(
    'search and filter survive controller updates and the page rebuild',
    (tester, h) async {
      await h.controller.toggleFavoriteLocation(_saoPaulo);
      await h.mount(tester);
      await _tap(tester, 'locations-filter-favorites');
      await tester.enterText(
        find.byKey(const ValueKey('locations-search')),
        'sao',
      );
      await h.controller.refreshLocations();
      await h.mount(tester);
      expect(
        tester
            .widget<TextField>(find.byKey(const ValueKey('locations-search')))
            .controller!
            .text,
        'sao',
      );
      expect(
        tester
            .widget<ChoiceChip>(
              find.byKey(const ValueKey('locations-filter-favorites')),
            )
            .selected,
        isTrue,
      );
      expect(
        find.byKey(const ValueKey('location-sao-paulo-01')),
        findsOneWidget,
      );
      expect(find.byKey(const ValueKey('location-paris-01')), findsNothing);
    },
  );

  for (final (String place, List<String> path, String shown)
      in <(String, List<String>, String)>[
        ('countries', <String>[], 'browse-country-DE'),
        ('cities', <String>['browse-country-DE'], 'browse-city-DE-frankfurt'),
        (
          'servers',
          <String>['browse-country-DE', 'browse-city-DE-frankfurt'],
          'location-frankfurt-01',
        ),
        // Nothing to show under this filter: the catalogue is still there.
        (
          'no favorite',
          <String>['locations-filter-favorites'],
          'locations-empty',
        ),
      ]) {
    _locationsTest('a remote refreshes a loaded catalogue in place, from the '
        '$place', (tester, h) async {
      final semantics = tester.ensureSemantics();
      await h.mount(tester, searchAll: false, television: true);
      for (final String key in path) {
        await _tap(tester, key);
        await tester.pumpAndSettle();
      }
      final Finder refresh = find.byKey(const ValueKey('locations-refresh'));
      await _ensureVisible(tester, refresh);
      expect(tester.getSize(refresh).shortestSide, greaterThanOrEqualTo(48));
      // One button named for a screen reader.
      expect(
        tester.getSemantics(refresh),
        isSemantics(
          tooltip: 'Actualiser',
          isButton: true,
          isEnabled: true,
          hasTapAction: true,
        ),
      );

      final RemoteReader remote = RemoteReader(tester, const <Finder>[]);
      Focus.of(
        tester.element(
          find.descendant(
            of: find.byKey(const ValueKey('locations-filter-all')),
            matching: find.byType(Text),
          ),
        ),
      ).requestFocus();
      await tester.pump();
      await remote.pressTo(
        refresh,
        arrow: LogicalKeyboardKey.arrowRight,
        limit: 3,
      );

      final Completer<List<Location>> answer = Completer<List<Location>>();
      h.api.next = answer.future;
      final int before = h.api.reads;
      await tester.sendKeyEvent(LogicalKeyboardKey.select);
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 100));
      expect(h.api.reads, before + 1);
      expect(find.byKey(const ValueKey('locations-loading')), findsOneWidget);
      // The remote keeps its place, and a second press asks nothing more.
      expect(focusIsIn(refresh), isTrue);
      await tester.sendKeyEvent(LogicalKeyboardKey.select);
      await tester.pump();
      expect(h.api.reads, before + 1);

      answer.complete(_catalog);
      await tester.pumpAndSettle();
      expect(focusIsIn(refresh), isTrue);
      expect(find.byKey(ValueKey(shown)), findsOneWidget);
      expect(h.controller.notice, isNull);
      expect(tester.takeException(), isNull);
      semantics.dispose();
    });
  }

  _locationsTest('a remote keeps its place on the star it presses', (
    tester,
    h,
  ) async {
    await h.mount(tester, television: true);
    final Finder row = find.byKey(
      const ValueKey('select-location-sao-paulo-01'),
    );
    final Finder star = find.byKey(
      const ValueKey('favorite-location-sao-paulo-01'),
    );
    await _ensureVisible(tester, star);
    Focus.of(
      tester.element(
        find.descendant(of: row, matching: find.byType(Text)).first,
      ),
    ).requestFocus();
    await tester.pump();
    final RemoteReader remote = RemoteReader(tester, const <Finder>[]);
    await remote.pressTo(star, arrow: LogicalKeyboardKey.arrowRight, limit: 1);

    final Completer<void> gate = Completer<void>();
    h.preferences.writeGate = gate.future;
    // Pressed again while the choice is stored: nothing, and never the row
    // beside it, which would change the server.
    for (var press = 0; press < 2; press++) {
      await tester.sendKeyEvent(LogicalKeyboardKey.select);
      await tester.pumpAndSettle();
      expect(focusIsIn(star), isTrue);
      expect(
        find.byKey(const ValueKey('location-change-dialog')),
        findsNothing,
      );
      expect(h.controller.isFavoriteLocation('sao-paulo-01'), isTrue);
    }

    gate.complete();
    await tester.pumpAndSettle();
    expect(h.preferences.favorites, <String>{'sao-paulo-01'});
    await tester.sendKeyEvent(LogicalKeyboardKey.select);
    await tester.pumpAndSettle();
    expect(h.preferences.favorites, isEmpty);
    expect(focusIsIn(star), isTrue);
    expect(tester.takeException(), isNull);
  });

  _locationsTest('an empty catalogue has a single refresh action', (
    tester,
    h,
  ) async {
    await h.mount(tester, television: true);
    expect(find.byKey(const ValueKey('locations-refresh')), findsNothing);
    expect(find.text('Actualiser'), findsOneWidget);
  }, setup: (h) => h.api.catalog = []);

  _locationsTest('a phone can still pull the page to refresh', (
    tester,
    h,
  ) async {
    await h.mount(tester, searchAll: false);
    expect(find.byKey(const ValueKey('locations-refresh')), findsOneWidget);
    final int before = h.api.reads;
    await tester.fling(
      find.byKey(const ValueKey('locations-filter-all')),
      const Offset(0, 400),
      1000,
    );
    await tester.pumpAndSettle();
    expect(h.api.reads, before + 1);
  });

  for (final width in [412.0, 900.0]) {
    _locationsTest(
      'Tab and Enter refresh a loaded catalogue at ${width}dp and leave '
      'the filter checked',
      (tester, h) async {
        tester.view.physicalSize = Size(width, 915);
        await h.mount(tester, searchAll: false);
        final filter = find.byKey(const ValueKey('locations-filter-p2p'));
        final refresh = find.byKey(const ValueKey('locations-refresh'));
        await _tap(tester, 'locations-filter-p2p');
        await tester.pumpAndSettle();
        Focus.of(
          tester.element(
            find.descendant(of: filter, matching: find.byType(Text)),
          ),
        ).requestFocus();
        await tester.pump();
        await tester.sendKeyEvent(LogicalKeyboardKey.tab);
        await tester.pumpAndSettle();
        expect(focusIsIn(refresh), isTrue);
        final chip = tester.widget<ChoiceChip>(filter);
        expect(chip.selected, isTrue);
        expect(chip.showCheckmark, isTrue);
        expect(chip.avatar, isNull);
        final before = h.api.reads;
        await tester.sendKeyEvent(LogicalKeyboardKey.enter);
        await tester.pumpAndSettle();
        expect(h.api.reads, before + 1);
        expect(focusIsIn(refresh), isTrue);
        expect(tester.widget<ChoiceChip>(filter).selected, isTrue);
      },
      setup: (h) => h.api.catalog = _p2pCatalog,
    );
  }

  _locationsTest(
    'an empty catalogue can retry and loading never displays a false empty state',
    (tester, h) async {
      await h.mount(tester);
      expect(find.byKey(const ValueKey('locations-empty')), findsOneWidget);
      final response = Completer<List<Location>>();
      h.api.next = response.future;
      await _tap(tester, 'locations-empty-action');
      await tester.pump();
      expect(find.byKey(const ValueKey('locations-loading')), findsOneWidget);
      expect(find.byKey(const ValueKey('locations-empty')), findsNothing);
      response.complete(_catalog);
      await tester.pumpAndSettle();
      expect(find.byType(CountryFlag), findsNWidgets(3));
      expect(find.byKey(const ValueKey('locations-loading')), findsNothing);
    },
    setup: (h) => h.api.catalog = [],
  );

  for (final locale in AppLanguages.supportedLocales) {
    final language = locale.toLanguageTag();
    for (final theme in [ThemeMode.light, ThemeMode.dark]) {
      _locationsTest(
        'locations remain usable at 320dp and 200% text ($language, ${theme.name})',
        (tester, h) async {
          tester.view.physicalSize = const Size(320, 640);
          tester.platformDispatcher.textScaleFactorTestValue = 2;
          addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
          await h.mount(tester, locale: locale, theme: theme);
          await tester.enterText(
            find.byKey(const ValueKey('locations-search')),
            'Paris',
          );
          await tester.pumpAndSettle();
          await _tap(tester, 'favorite-location-paris-01');
          await tester.pumpAndSettle();
          expect(h.controller.isFavoriteLocation('paris-01'), isTrue);
          for (final key in [
            'locations-filter-favorites',
            'locations-clear-search',
            'favorite-location-paris-01',
          ]) {
            await _ensureVisible(tester, find.byKey(ValueKey(key)));
            expect(find.byKey(ValueKey(key)).hitTestable(), findsOneWidget);
          }
          await _tap(tester, 'locations-filter-favorites');
          await tester.pumpAndSettle();
          await _tap(tester, 'favorite-location-paris-01');
          await tester.pumpAndSettle();
          await _ensureVisible(
            tester,
            find.byKey(const ValueKey('locations-empty-action')),
          );
          expect(
            find.byKey(const ValueKey('locations-empty-action')).hitTestable(),
            findsOneWidget,
          );
          await _tap(tester, 'locations-empty-action');
          await tester.pumpAndSettle();
          await _tap(tester, 'locations-filter-all');
          await tester.pumpAndSettle();
          await _tap(tester, 'select-country-BR');
          await tester.pumpAndSettle();
          expect(
            find.byKey(const ValueKey('location-change-dialog')),
            findsOneWidget,
          );
          await _ensureVisible(
            tester,
            find.byKey(const ValueKey('location-change-confirm')),
          );
          expect(
            find.byKey(const ValueKey('location-change-confirm')).hitTestable(),
            findsOneWidget,
          );
          await _tap(tester, 'location-change-cancel');
          await tester.pumpAndSettle();
          expect(h.tunnel.actions, isEmpty);
          expect(tester.takeException(), isNull);
        },
      );
    }
  }
}

void _locationsTest(
  String name,
  Future<void> Function(WidgetTester, _LocationsHarness) body, {
  void Function(_LocationsHarness)? setup,
}) {
  testWidgets(name, (tester) async {
    tester.view.physicalSize = const Size(900, 1400);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    final h = _LocationsHarness();
    try {
      setup?.call(h);
      await h.controller.initialize();
      await body(tester, h);
    } finally {
      await tester.pumpWidget(const SizedBox.shrink());
      h.controller.dispose();
      await h.tunnel.dispose();
    }
  });
}

Future<void> _tap(WidgetTester tester, String key) async {
  final finder = find.byKey(ValueKey(key));
  await _ensureVisible(tester, finder);
  await tester.tap(finder);
}

void _expectSingleLineCount(WidgetTester tester, Finder browse, String label) {
  final text = find.descendant(of: browse, matching: find.text(label));
  expect(text, findsOneWidget);
  final paragraph = tester.renderObject<RenderParagraph>(text);
  final painter = TextPainter(
    text: paragraph.text,
    textDirection: paragraph.textDirection,
    textScaler: paragraph.textScaler,
    locale: paragraph.locale,
  )..layout(maxWidth: paragraph.size.width);
  try {
    expect(paragraph.textScaler.scale(11), 22);
    expect(
      painter.computeLineMetrics(),
      hasLength(1),
      reason: '$label must remain readable without wrapping at 200% text',
    );
  } finally {
    painter.dispose();
  }
}

void _expectForwardBrowseChevron(
  WidgetTester tester,
  Finder browse, {
  required bool rtl,
}) {
  final iconFinder = find.descendant(of: browse, matching: find.byType(Icon));
  final icon = tester.widget<Icon>(iconFinder);
  expect(icon.icon, Icons.chevron_right_rounded);
  expect(icon.icon!.matchTextDirection, isTrue);
  final mirror = find.descendant(
    of: iconFinder,
    matching: find.byType(Transform),
  );
  if (rtl) {
    expect(mirror, findsOneWidget);
    expect(tester.widget<Transform>(mirror).transform.entry(0, 0), -1);
  } else {
    expect(mirror, findsNothing);
  }
}

Future<void> _ensureVisible(WidgetTester tester, Finder finder) async {
  if (finder.evaluate().isEmpty) {
    final scrollable = find.byType(Scrollable).first;
    tester.state<ScrollableState>(scrollable).position.jumpTo(0);
    await tester.pump();
    await tester.scrollUntilVisible(
      finder,
      220,
      scrollable: scrollable,
      maxScrolls: 80,
    );
  }
  await tester.ensureVisible(finder);
  await tester.pump();
}

class _LocationsHarness {
  _LocationsHarness() {
    controller = VpnAppController(
      api: api,
      sessionStore: session,
      preferences: preferences,
      tunnel: tunnel,
    );
  }
  final api = _LocationsApi();
  final preferences = _LocationsPreferences();
  final tunnel = _LocationsTunnel();
  final session = _LocationsSession();
  late final VpnAppController controller;
  int selectedCalls = 0;
  bool _initialSearchOpened = false;

  Future<void> mount(
    WidgetTester tester, {
    Locale locale = const Locale('fr'),
    ThemeMode theme = ThemeMode.light,
    bool primaryOnly = false,
    bool searchAll = true,
    bool isActive = true,
    bool television = false,
  }) async {
    await tester.pumpWidget(
      MaterialApp(
        locale: locale,
        theme: FuzeVpnTheme.light(),
        darkTheme: FuzeVpnTheme.dark(),
        themeMode: theme,
        localizationsDelegates: AppLocalizationDelegates.all,
        supportedLocales: AppLocalizations.supportedLocales,
        // As the application does around its navigator.
        builder: television
            ? (_, child) => TelevisionRemote(child: child!)
            : null,
        home: Scaffold(
          body: primaryOnly
              ? AnimatedBuilder(
                  animation: controller,
                  builder: (context, _) =>
                      PrimaryVpnAction(controller: controller),
                )
              : DeviceProfileScope(
                  profile: DeviceProfile(television: television),
                  child: LocationsPage(
                    controller: controller,
                    isActive: isActive,
                    onLocationSelected: () => selectedCalls++,
                  ),
                ),
        ),
      ),
    );
    await tester.pumpAndSettle();
    if (!primaryOnly && !_initialSearchOpened) {
      _initialSearchOpened = true;
      if (searchAll && controller.locations.isNotEmpty) {
        // All fixture server names contain 'a'; exercise leaf behavior through
        // the actual global search, while hierarchy tests start at countries.
        await tester.enterText(
          find.byKey(const ValueKey('locations-search')),
          'a',
        );
        await tester.pumpAndSettle();
      }
    }
  }
}

class _LocationsApi implements VpnApiRepository {
  List<Location> catalog = _catalog;
  Future<List<Location>> Function()? catalogueLoader;
  Future<List<Location>>? next;
  ApiException? registrationFailure;
  List<Location>? catalogAfterRegistration;
  final registeredLocations = <String>[];
  int reads = 0;
  @override
  Future<List<Location>> locations() async {
    reads++;
    if (catalogueLoader != null) return catalogueLoader!();
    return next == null ? catalog : await next!;
  }

  @override
  Future<UserProfile> me(String token) async => _profile;
  @override
  Future<DeviceList> listDevices(String token) async =>
      const DeviceList(limit: 2, devices: []);
  @override
  Future<AuthSession> login({
    required String email,
    required String password,
  }) async =>
      AuthSession(accessToken: 'fixture-token', expiresAt: DateTime.utc(2099));
  @override
  Future<void> logout(String token) async {}
  @override
  Future<DeviceConfiguration> registerDevice({
    required String token,
    required String name,
    required String publicKey,
    required String locationId,
    bool requestIpv6 = false,
  }) async {
    registeredLocations.add(locationId);
    if (catalogAfterRegistration != null) catalog = catalogAfterRegistration!;
    final failure = registrationFailure;
    if (failure != null) throw failure;
    return const DeviceConfiguration(
      deviceId: 'fixture-device',
      address: '10.0.0.2/32',
      dns: ['1.1.1.1'],
      serverPublicKey: 'fixture-public-key',
      endpoint: 'fixture.invalid:51820',
      allowedIps: ['0.0.0.0/0'],
    );
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _DuplicateCatalogueTransport extends ApiHttpTransport {
  @override
  Future<ApiHttpResponse> send(ApiHttpRequest request) async => ApiHttpResponse(
    statusCode: 200,
    headers: const {},
    body: jsonEncode({
      'locations': [
        for (final (country, city) in [
          ('DE', 'Frankfurt'),
          ('BR', 'Sao Paulo'),
        ])
          {
            'id': 'shared-01',
            'city': city,
            'country_code': country,
            'display_name': '$city Shared',
            'supported_protocols': ['wireguard'],
          },
      ],
    }),
  );
}

Map<String, Object?> _row(Location location) => {
  'id': location.id,
  'city': location.city,
  'country_code': location.countryCode,
  'display_name': location.displayName,
  'supported_protocols': ['wireguard', 'openvpn'],
};

class _CatalogueTransport extends ApiHttpTransport {
  _CatalogueTransport(this.rows);
  final List<Map<String, Object?>> rows;

  @override
  Future<ApiHttpResponse> send(ApiHttpRequest request) async => ApiHttpResponse(
    statusCode: 200,
    headers: const {},
    body: jsonEncode({'locations': rows}),
  );
}

class _LocationsSession implements SecureSessionStore {
  AuthSession? value = AuthSession(
    accessToken: 'fixture-token',
    expiresAt: DateTime.utc(2099),
  );
  @override
  Future<AuthSession?> readSession() async => value;
  @override
  Future<void> writeSession(AuthSession session, {String? userId}) async =>
      value = session;
  @override
  Future<String?> readCurrentDeviceId({required String userId}) async => null;
  @override
  Future<void> writeCurrentDeviceId({
    required String userId,
    required String deviceId,
  }) async {}
  @override
  Future<SessionTerminationResult> clearSession({bool expired = false}) async {
    value = null;
    return const SessionTerminationResult.complete();
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _LocationsPreferences
    implements AppPreferenceStore, FavoriteLocationStore {
  Set<String> favorites = {};
  Completer<Set<String>>? favoriteRead;
  final selectedWrites = <String>[];
  Future<void>? writeGate;
  Future<void>? selectedGate;
  bool failWrite = false;
  bool failRead = false;
  bool failSelectedWrite = false;
  NativeVpnException? selectedReadFailure;
  @override
  Future<Set<String>> readFavoriteLocations() async {
    if (failRead) throw const NativeVpnException('fixture_read_failed');
    if (favoriteRead != null) return favoriteRead!.future;
    return Set.of(favorites);
  }

  @override
  Future<void> writeFavoriteLocations(Set<String> locationIds) async {
    if (writeGate != null) await writeGate;
    if (failWrite) throw const NativeVpnException('fixture_write_failed');
    favorites = Set.of(locationIds);
  }

  @override
  Future<String?> readThemeMode() async => null;
  @override
  Future<String?> readLocale() async => 'fr';
  @override
  Future<String?> readSelectedProtocol() async => null;
  @override
  Future<String?> readSelectedLocation() async =>
      selectedReadFailure == null ? null : throw selectedReadFailure!;
  @override
  Future<bool?> readVerificationNeeded({required String userId}) async => false;
  @override
  Future<void> writeVerificationNeeded({
    required String userId,
    required bool value,
  }) async {}
  @override
  Future<void> writeSelectedLocation(String value) async {
    selectedWrites.add(value);
    await selectedGate;
    if (failSelectedWrite) {
      throw const NativeVpnException('secure_storage_write_failed');
    }
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _LocationsTunnel implements VpnTunnelGateway {
  final events = StreamController<VpnRuntimeState>.broadcast();
  Future<void> dispose() => events.close();
  int unexpectedCalls = 0;
  final actions = <String>[];
  Future<bool>? permissionGate;
  Future<void>? disconnectGate;
  VpnRuntimeState observed = const VpnRuntimeState(phase: VpnRuntimePhase.idle);
  @override
  Stream<VpnRuntimeState> get states => events.stream;
  @override
  Future<VpnRuntimeState> getState() async => observed;
  @override
  Future<bool> requestVpnPermission() async {
    actions.add('permission');
    return permissionGate == null ? true : await permissionGate!;
  }

  @override
  Future<String> getOrCreateWireGuardPublicKey({
    required String accountId,
  }) async => 'fixture-public-key';
  @override
  Future<void> connectWireGuard({
    required String accountId,
    required DeviceConfiguration configuration,
    required Location location,
  }) async {
    actions.add('connect:${location.id}');
    observed = const VpnRuntimeState(
      phase: VpnRuntimePhase.connected,
      protocol: VpnProtocol.wireGuard,
    );
    events.add(observed);
  }

  @override
  Future<void> disconnect() async {
    actions.add('disconnect');
    await disconnectGate;
    observed = const VpnRuntimeState(phase: VpnRuntimePhase.idle);
    events.add(observed);
  }

  // Read for display after each settled tunnel state: never a tunnel action.
  @override
  Future<OpenVpnCertificateStatus> getOpenVpnCertificateStatus({
    required String accountId,
    required String deviceId,
  }) async => const OpenVpnCertificateStatus(
    phase: OpenVpnCertificatePhase.missing,
    renewalPending: false,
  );

  @override
  dynamic noSuchMethod(Invocation invocation) {
    unexpectedCalls++;
    return super.noSuchMethod(invocation);
  }
}
