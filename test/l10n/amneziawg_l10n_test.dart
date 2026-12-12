import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/l10n/app_copy.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/generated/app_localizations.dart';

const _keys = <String>[
  'connection.protocolAmneziaWgHint',
  'connection.amneziaLocationLocked',
  'action.removeAmneziaProfile',
  'connection.removeAmneziaTitle',
  'connection.removeAmneziaBody',
  'connection.removeOnlyAmneziaBody',
  'connection.renewAmneziaTitle',
  'connection.renewAmneziaBody',
  'connection.amneziaActivating',
  'connection.amneziaConflict',
  'connection.amneziaTimeout',
  'connection.amneziaRemoved',
];

void main() {
  test('AmneziaWG actions and states are localized in every language', () {
    for (final language in AppLanguages.all) {
      final strings = lookupAppLocalizations(language.locale);
      final texts = {
        for (final key in _keys) key: AppCopy.resolve(strings, key),
      };
      for (final MapEntry(:key, :value) in texts.entries) {
        final reason = '${language.tag} $key';
        expect(value.trim(), isNotEmpty, reason: reason);
        expect(value, isNot(key), reason: reason);
        expect(value, isNot(contains('{')), reason: reason);
        if (key == 'connection.protocolAmneziaWgHint') {
          expect(value, contains('UDP'), reason: reason);
        } else if (key != 'connection.removeOnlyAmneziaBody') {
          expect(value, contains('AmneziaWG'), reason: reason);
        }
      }
      expect(
        texts['connection.renewAmneziaBody'],
        contains('FuzeVPN'),
        reason: language.tag,
      );
      expect(
        texts['connection.removeOnlyAmneziaBody'],
        isNot(texts['connection.removeAmneziaBody']),
        reason: language.tag,
      );
      expect(
        AppCopy.resolve(
          strings,
          'connection.unavailable',
          arguments: const {'protocol': 'AmneziaWG'},
        ),
        contains('AmneziaWG'),
        reason: language.tag,
      );
    }
  });

  test('removing the last profile explicitly warns about account quota', () {
    final fr = lookupAppLocalizations(const Locale('fr'));
    final en = lookupAppLocalizations(const Locale('en'));
    expect(
      AppCopy.resolve(fr, 'connection.removeOnlyAmneziaBody'),
      contains('supprimera l’appareil du compte et libérera sa place'),
    );
    expect(
      AppCopy.resolve(en, 'connection.removeOnlyAmneziaBody'),
      contains('remove the device from your account and free up a device slot'),
    );
    expect(
      AppCopy.resolve(fr, 'connection.removeAmneziaBody'),
      contains('Les autres profils seront conservés'),
    );
    expect(
      AppCopy.resolve(en, 'connection.removeAmneziaBody'),
      contains('Other profiles will be kept'),
    );
  });
}
