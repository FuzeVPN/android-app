import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';

/// Gives Flutter's [LicensePage] the title of the menu entry that opens it.
/// The page always titles itself with [MaterialLocalizations.licensesPageTitle]
/// ("Licenses"), while the account menu reads "Component licenses" in every
/// language. Only that title changes: the other texts of the page come from
/// the app's own Material translation.
class LicensesTitle extends StatelessWidget {
  const LicensesTitle({super.key, required this.title, required this.child});

  final String title;
  final Widget child;

  @override
  Widget build(BuildContext context) => Localizations.override(
    context: context,
    delegates: <LocalizationsDelegate<Object?>>[
      _LicensesTitleDelegate(MaterialLocalizations.of(context), title),
    ],
    child: child,
  );
}

class _LicensesTitleDelegate
    extends LocalizationsDelegate<MaterialLocalizations> {
  const _LicensesTitleDelegate(this.base, this.title);

  final MaterialLocalizations base;
  final String title;

  @override
  bool isSupported(Locale locale) => true;

  @override
  Future<MaterialLocalizations> load(Locale locale) =>
      SynchronousFuture<MaterialLocalizations>(
        _LicensesTitleLocalizations(base, title),
      );

  @override
  bool shouldReload(_LicensesTitleDelegate old) =>
      old.base != base || old.title != title;
}

/// What the license page reads, checked in Flutter 3.47.8: its title and the
/// count of licenses, the back and close buttons, and the metrics of the
/// script. Any other text would be in English.
class _LicensesTitleLocalizations extends DefaultMaterialLocalizations {
  _LicensesTitleLocalizations(this._base, this.licensesPageTitle);

  final MaterialLocalizations _base;

  @override
  final String licensesPageTitle;

  @override
  String licensesPackageDetailText(int licenseCount) =>
      _base.licensesPackageDetailText(licenseCount);

  @override
  String get backButtonTooltip => _base.backButtonTooltip;

  @override
  String get closeButtonTooltip => _base.closeButtonTooltip;

  @override
  ScriptCategory get scriptCategory => _base.scriptCategory;
}
