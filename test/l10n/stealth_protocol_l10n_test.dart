// Les libellés de protocole et les conseils de connexion doivent correspondre
// dans les 70 langues prises en charge.
import 'dart:convert';
import 'dart:io';

import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/l10n/app_copy.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/generated/app_localizations.dart';

const _keys = <String>[
  'connection.protocolAutomatic',
  'connection.protocolAutomaticHint',
  'connection.protocolAutomaticDirectHint',
  'connection.protocolWireGuardHint',
  'connection.protocolAmneziaWgHint',
  'connection.protocolOpenVpnHint',
  'connection.protocolStealth',
  'connection.protocolStealthHint',
  'action.update',
];

void main() {
  test('les textes de référence en français et en anglais', () {
    final fr = lookupAppLocalizations(const Locale('fr'));
    expect(
      <String>[for (final key in _keys) AppCopy.resolve(fr, key)],
      [
        'Automatique',
        'Essaie WireGuard, puis AmneziaWG et enfin Furtif, '
            'selon leur disponibilité.',
        'Essaie WireGuard, puis AmneziaWG si disponible.',
        'Rapide et sûr : le meilleur choix au quotidien.',
        'Tunnel UDP direct, uniquement sur les serveurs compatibles.',
        'Sélection manuelle uniquement. Très compatible, plus lent que '
            'WireGuard.',
        'Furtif',
        'Pour les réseaux et les pays qui bloquent les VPN : fait passer la '
            'connexion pour du trafic Web ordinaire. Plus lent : à garder en '
            'secours.',
        'Mettre à jour',
      ],
    );
    final en = lookupAppLocalizations(const Locale('en'));
    expect(
      <String>[for (final key in _keys) AppCopy.resolve(en, key)],
      [
        'Automatic',
        'Tries WireGuard, then AmneziaWG, then Stealth, depending on '
            'availability.',
        'Tries WireGuard, then AmneziaWG if available.',
        'Fast and secure: the best everyday choice.',
        'Direct UDP tunnel on compatible servers only.',
        'Manual selection only. Widely compatible, slower than WireGuard.',
        'Stealth',
        'For networks and countries that block VPNs: makes your connection '
            'look like ordinary web traffic. Slower: keep it as a fallback.',
        'Update',
      ],
    );
  });

  test(
    'la tuile et la notification reprennent le libellé de l’application',
    () {
      for (final language in AppLanguages.all) {
        final source = File('lib/l10n/translations/${language.tag}.json');
        final pack =
            jsonDecode(source.readAsStringSync()) as Map<String, dynamic>;
        final android = pack['android'] as Map<String, dynamic>;
        final l = lookupAppLocalizations(language.locale);
        expect(
          android['vpn_protocol_stealth'],
          AppCopy.resolve(l, 'connection.protocolStealth'),
          reason: language.tag,
        );
      }
    },
  );

  test('les protocoles automatiques sont nommés dans l’ordre (70 langues)', () {
    expect(AppLanguages.all, hasLength(70));
    for (final language in AppLanguages.all) {
      final l = lookupAppLocalizations(language.locale);
      final texts = <String, String>{
        for (final key in _keys) key: AppCopy.resolve(l, key),
      };
      for (final MapEntry(:key, :value) in texts.entries) {
        expect(value.trim(), isNotEmpty, reason: '${language.tag} $key');
        expect(value, isNot(contains('{')), reason: '${language.tag} $key');
      }
      expect(
        texts.values.toSet(),
        hasLength(_keys.length),
        reason: '${language.tag}: two options share a text',
      );
      final stealth = texts['connection.protocolStealth']!;
      expect(stealth, language.tag == 'fr' ? 'Furtif' : 'Stealth');
      final automatic = texts['connection.protocolAutomaticHint']!;
      final direct = texts['connection.protocolAutomaticDirectHint']!;
      for (final hint in [automatic, direct]) {
        expect(hint, contains('WireGuard'), reason: language.tag);
        expect(
          hint.indexOf('AmneziaWG'),
          greaterThan(hint.indexOf('WireGuard')),
          reason: language.tag,
        );
        expect(hint, isNot(contains('OpenVPN')), reason: language.tag);
      }
      expect(
        automatic.indexOf(stealth),
        greaterThan(automatic.indexOf('AmneziaWG')),
        reason: language.tag,
      );
      expect(direct, isNot(contains(stealth)), reason: language.tag);
      expect(
        texts['connection.protocolOpenVpnHint'],
        contains('WireGuard'),
        reason: language.tag,
      );
      expect(
        texts['connection.protocolStealthHint'],
        contains('VPN'),
        reason: language.tag,
      );
      expect(
        AppCopy.resolve(l, 'notice.apiUnreachable.stealth'),
        contains(texts['connection.protocolAutomatic']),
        reason: '${language.tag}: Automatic is named alike',
      );
    }
  });
}
