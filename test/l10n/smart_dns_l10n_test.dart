// SmartDNS: its texts exist in every language, keep the names a subscriber
// reads on the service and on the home's devices, and say distinct things.
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/l10n/app_copy.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/generated/app_localizations.dart';

const _keys = <String>[
  'smartDns.description',
  'smartDns.authorized',
  'smartDns.noIp',
  'smartDns.current',
  'smartDns.matches',
  'smartDns.allow',
  'smartDns.replace',
  'smartDns.homeHint',
  'smartDns.removeConfirm',
  'smartDns.vpnOn',
  'smartDns.otherVpn',
  'smartDns.ipv4Required',
  'smartDns.notPublic',
  'smartDns.taken',
  'smartDns.changeLimited',
  'smartDns.nextChange',
  'smartDns.networkChanged',
  'smartDns.setup',
  'smartDns.copied',
  'smartDns.copyFailed',
  'smartDns.fallback',
  'smartDns.nodeUnavailable',
  'smartDns.services',
];

/// What the texts that take a value are given.
const _arguments = <String, Object?>{
  'date': '14 mars 16:37',
  'address': '51.15.0.10',
};

/// The names, and the values, kept as they are written everywhere.
const _kept = <String, List<String>>{
  'smartDns.description': <String>['VPN'],
  'smartDns.removeConfirm': <String>['SmartDNS'],
  'smartDns.vpnOn': <String>['VPN'],
  'smartDns.otherVpn': <String>['VPN'],
  'smartDns.nextChange': <String>['14 mars 16:37'],
  'smartDns.copied': <String>['51.15.0.10'],
  'smartDns.ipv4Required': <String>['SmartDNS', 'IPv4'],
  'smartDns.setup': <String>['DNS'],
  'smartDns.nodeUnavailable': <String>['SmartDNS'],
};

/// Whole sentences: none reads the same in two unrelated languages.
const _sentences = <String>[
  'smartDns.description',
  'smartDns.homeHint',
  'smartDns.removeConfirm',
  'smartDns.vpnOn',
  'smartDns.notPublic',
  'smartDns.setup',
];

String _text(Locale locale, String key) =>
    AppCopy.resolve(lookupAppLocalizations(locale), key, arguments: _arguments);

void main() {
  test('les textes de référence en français et en anglais', () {
    const fr = Locale('fr');
    expect(_text(fr, 'smartDns.title'), 'SmartDNS');
    expect(_text(fr, 'smartDns.authorized'), 'Adresse autorisée');
    expect(_text(fr, 'smartDns.allow'), 'Autoriser cette adresse');
    expect(
      _text(fr, 'smartDns.homeHint'),
      'À faire sur le Wi-Fi de votre domicile. En données mobiles, '
      'l’adresse serait celle de votre opérateur, pas celle de votre '
      'domicile.',
    );
    expect(
      _text(fr, 'smartDns.vpnOn'),
      'Déconnectez le VPN pour voir et autoriser l’adresse de votre réseau.',
    );
    expect(
      _text(fr, 'smartDns.nextChange'),
      'Prochain changement possible : 14 mars 16:37',
    );
    const en = Locale('en');
    expect(_text(en, 'smartDns.authorized'), 'Authorized address');
    expect(_text(en, 'smartDns.replace'), 'Replace with this address');
    expect(
      _text(en, 'smartDns.taken'),
      'This address is already authorized by another account.',
    );
    expect(
      _text(en, 'smartDns.setup'),
      'Once your address is authorized, enter these DNS addresses in the '
      'network settings of your TV, console or router.',
    );
  });

  test('chaque texte existe et garde les noms du service (70 langues)', () {
    expect(AppLanguages.all, hasLength(70));
    for (final language in AppLanguages.all) {
      final String tag = language.tag;
      expect(_text(language.locale, 'smartDns.title'), 'SmartDNS', reason: tag);
      final Map<String, String> texts = <String, String>{
        for (final String key in _keys) key: _text(language.locale, key),
      };
      for (final MapEntry<String, String> entry in texts.entries) {
        final String text = entry.value;
        final String reason = '$tag ${entry.key}';
        expect(text.trim(), text, reason: reason);
        expect(text, isNotEmpty, reason: reason);
        expect(text, isNot(contains('{')), reason: reason);
        expect(text, isNot(contains('\n')), reason: reason);
        for (final String name in _kept[entry.key] ?? const <String>[]) {
          expect(text, contains(name), reason: reason);
        }
      }
      // Each message says a different thing.
      expect(texts.values.toSet(), hasLength(_keys.length), reason: tag);
      // The two buttons and the two labels stay short enough for a phone.
      for (final String key in <String>[
        'smartDns.authorized',
        'smartDns.current',
        'smartDns.allow',
        'smartDns.replace',
      ]) {
        expect(texts[key]!.length, lessThan(60), reason: '$tag $key');
      }
    }
  });

  test('aucune langue ne reprend les phrases d’une autre', () {
    for (final String key in _sentences) {
      final Map<String, String> owners = <String, String>{};
      for (final language in AppLanguages.all) {
        final String text = _text(language.locale, key);
        expect(
          owners[text],
          isNull,
          reason: '$key: ${language.tag} repeats ${owners[text]}',
        );
        owners[text] = language.tag;
      }
    }
  });
}
