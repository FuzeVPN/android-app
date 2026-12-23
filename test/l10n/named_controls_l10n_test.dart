import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/l10n/app_languages.dart';
import 'package:fuzevpn_android/l10n/generated/app_localizations.dart';

/// A text that sends the user to a control names it as the control does. In
/// Romanian, three texts named the VPN buttons with words no VPN button bore,
/// one of them the button that signs the account out.
void main() {
  String plain(String text) => text.toLowerCase().replaceAll('’', "'");

  final Map<String, (String, List<String>) Function(AppLocalizations)> texts =
      <String, (String, List<String>) Function(AppLocalizations)>{
        'trust_note': (l) => (l.trust_note, <String>[l.connection_disconnect]),
        'settings_background': (l) => (
          l.settings_background,
          <String>[l.connection_disconnect, l.nav_connection],
        ),
        'openvpnCleanup_complete': (l) =>
            (l.openvpnCleanup_complete, <String>[l.connection_connect]),
        'status_vpnRevokedDetail': (l) =>
            (l.status_vpnRevokedDetail, <String>[l.connection_connect]),
        'notice_apiUnreachable_stealth': (l) => (
          l.notice_apiUnreachable_stealth,
          <String>[
            l.connection_protocolAutomatic,
            l.connection_protocolStealth,
          ],
        ),
        'billing_playOnHold': (l) =>
            (l.billing_playOnHold, <String>[l.billing_manage]),
        'billing_playReceiptUnlinked': (l) =>
            (l.billing_playReceiptUnlinked, <String>[l.billing_manage]),
        'revoked_identity_device_limit': (l) => (
          l.notice_controller_message('revoked_identity_device_limit', ''),
          <String>[l.devices_manage],
        ),
      };

  for (final MapEntry(key: name, value: read) in texts.entries) {
    test('$name nomme les boutons comme eux (70 langues)', () {
      final List<String> wrong = <String>[];
      for (final Locale locale in AppLanguages.supportedLocales) {
        final (String text, List<String> controls) = read(
          lookupAppLocalizations(locale),
        );
        for (final String control in controls) {
          if (!plain(text).contains(plain(control))) {
            wrong.add('${locale.toLanguageTag()}: « $control » dans « $text »');
          }
        }
      }
      expect(wrong, isEmpty);
    });
  }
}
