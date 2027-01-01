import 'package:flutter/material.dart';

import '../l10n/app_copy.dart';
import '../l10n/app_languages.dart';
import 'country_flag.dart';
import 'fuze_design.dart';

/// The same language choices are available before and after authentication.
class LanguageSettings extends StatelessWidget {
  const LanguageSettings({
    super.key,
    required this.locale,
    required this.onChanged,
    this.compact = false,
  });

  final Locale? locale;
  final ValueChanged<Locale?> onChanged;
  final bool compact;

  @override
  Widget build(BuildContext context) {
    final language = AppLanguages.find(
      locale ?? (compact ? Localizations.localeOf(context) : null),
    );
    final label = Text(language?.name ?? context.copy('language.system'));
    if (compact) {
      return TextButton.icon(
        style: TextButton.styleFrom(
          side: BorderSide(color: Theme.of(context).colorScheme.outlineVariant),
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
        ),
        onPressed: () => _showPicker(context),
        icon: const Icon(Icons.language),
        label: label,
      );
    }
    return ListTile(
      minVerticalPadding: 16,
      leading: _LanguageFlag(country: language?.flag),
      title: Text(context.copy('settings.language')),
      subtitle: label,
      trailing: const Icon(Icons.chevron_right),
      onTap: () => _showPicker(context),
    );
  }

  Future<void> _showPicker(BuildContext context) => showModalBottomSheet<void>(
    context: context,
    showDragHandle: true,
    isScrollControlled: true,
    useSafeArea: true,
    builder: (sheetContext) => SafeArea(
      top: false,
      child: ConstrainedBox(
        constraints: BoxConstraints(
          maxHeight: MediaQuery.sizeOf(sheetContext).height * .8,
        ),
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 12),
          child: CustomScrollView(
            slivers: [
              SliverToBoxAdapter(
                child: Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 16),
                  child: FuzePageHeader(
                    title: sheetContext.copy('settings.language'),
                    compact: true,
                  ),
                ),
              ),
              SliverList.builder(
                itemCount: AppLanguages.sorted.length + 1,
                itemBuilder: _buildChoice,
              ),
              SliverToBoxAdapter(
                child: Padding(
                  padding: const EdgeInsets.fromLTRB(16, 16, 16, 20),
                  child: Text(
                    sheetContext.copy('settings.languageDescription'),
                    style: Theme.of(sheetContext).textTheme.bodySmall?.copyWith(
                      color: Theme.of(
                        sheetContext,
                      ).colorScheme.onSurfaceVariant,
                    ),
                  ),
                ),
              ),
            ],
          ),
        ),
      ),
    ),
  );

  Widget _buildChoice(BuildContext context, int index) {
    final language = index == 0 ? null : AppLanguages.sorted[index - 1];
    final selected = locale == language?.locale;
    return ListTile(
      key: ValueKey('language-${language?.tag ?? 'system'}'),
      minVerticalPadding: 14,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(8)),
      leading: _LanguageFlag(country: language?.flag),
      title: Text(language?.name ?? context.copy('language.system')),
      trailing: selected ? const Icon(Icons.check_circle) : null,
      selected: selected,
      onTap: () {
        Navigator.of(context).pop();
        onChanged(language?.locale);
      },
    );
  }
}

class _LanguageFlag extends StatelessWidget {
  const _LanguageFlag({required this.country});
  final String? country;

  @override
  Widget build(BuildContext context) {
    final code = country;
    return SizedBox(
      width: 28,
      child: code == null
          ? const Icon(Icons.language)
          : CountryFlag(countryCode: code, width: 28, height: 21),
    );
  }
}
