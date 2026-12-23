// Renouvellement automatique du certificat OpenVPN : textes des 70 langues.
// Les deux avis natifs ne demandent plus un « renouvellement du profil » que
// l'interface ne proposait pas.
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/l10n/app_copy.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/generated/app_localizations.dart';

String _native(AppLocalizations l, String code) => AppCopy.resolve(
  l,
  'notice.native.message',
  arguments: {'code': code, 'protocol': 'OpenVPN'},
);

/// Le mot « téléphone » de chaque langue : l'app sert aussi sur une tablette ou
/// un téléviseur. Le kinyarwanda disait déjà « appareil ».
const Map<String, String> _phone = {
  'am': 'ስልክ',
  'ar': 'هاتف',
  'az': 'telefon',
  'bg': 'телефон',
  'bn': 'ফোন',
  'cs': 'telefon',
  'da': 'telefon',
  'de': 'telefon',
  'el': 'τηλ',
  'en': 'phone',
  'es': 'teléfono',
  'et': 'telefon',
  'fa': 'تلفن',
  'fi': 'puheli',
  'fil': 'telepono',
  'fr': 'téléphone',
  'gu': 'ફોન',
  'ha': 'waya',
  'he': 'טלפון',
  'hi': 'फ़ोन',
  'hr': 'telefon',
  'hu': 'telefon',
  'hy': 'հեռախոս',
  'id': 'ponsel',
  'ig': 'ekwentị',
  'it': 'telefono',
  'ja': 'スマートフォン',
  'ka': 'ტელეფონ',
  'kk': 'телефон',
  'km': 'ទូរស័ព្ទ',
  'kn': 'ಫೋನ್',
  'ko': '휴대전화',
  'lo': 'ໂທລະສັບ',
  'lt': 'telefon',
  'lv': 'tālru',
  'mg': 'telefaon',
  'ml': 'ഫോണ',
  'mr': 'फोन',
  'ms': 'telefon',
  'my': 'ဖုန်း',
  'nb': 'telefon',
  'ne': 'फोन',
  'nl': 'telefoon',
  'or': 'ଫୋନ୍',
  'pa': 'ਫ਼ੋਨ',
  'pl': 'telefon',
  'ps': 'تلیفون',
  'pt': 'telefone',
  'ro': 'telefon',
  'ru': 'телефон',
  'rw': 'telefon',
  'si': 'දුරකථන',
  'sk': 'telef',
  'sl': 'telefon',
  'so': 'taleefan',
  'sq': 'telefon',
  'sr': 'телефон',
  'sv': 'telefon',
  'sw': 'simu',
  'ta': 'தொலைபேசி',
  'te': 'ఫోన్',
  'th': 'โทรศัพท์',
  'tr': 'telefon',
  'uk': 'телефон',
  'ur': 'فون',
  'uz': 'telefon',
  'vi': 'điện thoại',
  'yo': 'fóònù',
  'zh-Hans': '手机',
  'zh-Hant': '手機',
};

void main() {
  test('un certificat refusé parle de cet appareil, jamais d’un téléphone '
      '(70 langues)', () {
    const code = 'openvpn_identity_inconsistent';
    for (final language in AppLanguages.all) {
      final l = lookupAppLocalizations(language.locale);
      final message = _native(l, code).toLowerCase();
      expect(message, isNot(_native(l, '__unknown__').toLowerCase()));
      expect(
        message,
        isNot(contains(_phone[language.tag]!)),
        reason: language.tag,
      );
    }
    expect(
      _native(lookupAppLocalizations(const Locale('fr')), code),
      'Le certificat ne correspond pas à l’identité sécurisée de cet appareil. '
      'Aucun profil local n’a été remplacé.',
    );
  });

  test('les avis disent quoi faire quand le renouvellement automatique '
      'échoue', () {
    final fr = lookupAppLocalizations(const Locale('fr'));
    expect(
      _native(fr, 'openvpn_renewal_required'),
      'Le certificat OpenVPN n’a pas pu être renouvelé automatiquement. '
      'Relancez la connexion dans l’application.',
    );
    expect(
      _native(fr, 'openvpn_certificate_expired'),
      'Le certificat OpenVPN a expiré. Relancez la connexion dans '
      'l’application pour le renouveler.',
    );
    final en = lookupAppLocalizations(const Locale('en'));
    expect(
      _native(en, 'openvpn_renewal_required'),
      'The OpenVPN certificate could not be renewed automatically. '
      'Start a new connection in the app.',
    );
    expect(
      _native(en, 'openvpn_certificate_expired'),
      'The OpenVPN certificate has expired. Start a new connection in the '
      'app to renew it.',
    );
  });

  test('les deux avis nomment le certificat OpenVPN (70 langues)', () {
    for (final language in AppLanguages.all) {
      final l = lookupAppLocalizations(language.locale);
      final generic = _native(l, '__unknown__');
      final required = _native(l, 'openvpn_renewal_required');
      final expired = _native(l, 'openvpn_certificate_expired');
      for (final message in [required, expired]) {
        expect(message, contains('OpenVPN'), reason: language.tag);
        expect(message, isNot(generic), reason: language.tag);
        expect(message, isNot(contains('{')), reason: language.tag);
      }
      expect(required, isNot(expired), reason: language.tag);
    }
  });
}
