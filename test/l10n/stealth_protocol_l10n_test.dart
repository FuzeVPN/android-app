// Mode furtif, options de protocole de l'accueil : textes des 70 langues.
// WireGuard, OpenVPN et Stealth restent invariables ; Automatique se traduit,
// du même mot que les messages qui conseillent de le choisir.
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
  'connection.protocolOpenVpnHint',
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
        'Utilise WireGuard et essaie Stealth si WireGuard est bloqué.',
        'Utilise WireGuard.',
        'Rapide et sûr : le meilleur choix au quotidien.',
        'Éprouvé et très compatible, plus lent que WireGuard.',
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
        'Uses WireGuard and tries Stealth if WireGuard is blocked.',
        'Uses WireGuard.',
        'Fast and secure: the best everyday choice.',
        'Proven and widely compatible, slower than WireGuard.',
        'For networks and countries that block VPNs: makes your connection '
            'look like ordinary web traffic. Slower: keep it as a fallback.',
        'Update',
      ],
    );
  });

  test('chaque option a son texte, protocoles invariables (70 langues)', () {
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
      for (final key in <String>[
        'connection.protocolAutomaticHint',
        'connection.protocolAutomaticDirectHint',
        'connection.protocolOpenVpnHint',
      ]) {
        expect(texts[key], contains('WireGuard'), reason: language.tag);
      }
      expect(
        texts['connection.protocolAutomaticHint'],
        contains('Stealth'),
        reason: language.tag,
      );
      expect(
        texts['connection.protocolAutomaticDirectHint'],
        isNot(contains('Stealth')),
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
