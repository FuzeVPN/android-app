import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../app_controller.dart';
import '../app_theme.dart';
import '../core/device_profile.dart';
import '../l10n/app_copy.dart';

/// The text of [notice], or null when its title says it all here: the update
/// text explicitly directs the user to Google Play, which some devices lack.
String? noticeMessage(BuildContext context, AppNotice notice) =>
    notice.messageKey == 'notice.controller.message' &&
        notice.arguments['code'] == 'stealth_update_required' &&
        !DeviceProfile.of(context).updatesViaPlay
    ? null
    : context.copy(notice.messageKey, arguments: notice.arguments);

class NoticeCard extends StatelessWidget {
  const NoticeCard({
    super.key,
    required this.notice,
    required this.onDismiss,
    this.announced = true,
  });

  final AppNotice? notice;
  final VoidCallback onDismiss;

  /// False where another part of the page already says [notice] aloud.
  final bool announced;

  @override
  Widget build(BuildContext context) {
    final AppNotice? current = notice;
    if (current == null) return const SizedBox.shrink();
    final ColorScheme scheme = Theme.of(context).colorScheme;
    final (
      Color background,
      Color foreground,
      IconData symbol,
    ) = switch (current.kind) {
      AppNoticeKind.success => (
        scheme.secondaryContainer,
        scheme.onSecondaryContainer,
        Icons.check_circle_outline,
      ),
      AppNoticeKind.information => (
        scheme.surfaceContainerHigh,
        scheme.onSurface,
        Icons.info_outline,
      ),
      AppNoticeKind.error => (
        scheme.errorContainer,
        scheme.onErrorContainer,
        Icons.error_outline,
      ),
    };
    if (current.messageKey == 'network.ipv4Fallback') {
      return Semantics(
        liveRegion: true,
        child: Row(
          children: [
            const Icon(Icons.info_outline, size: 18),
            const SizedBox(width: 8),
            Expanded(
              child: Text(
                context.copy(current.messageKey),
                style: Theme.of(context).textTheme.bodySmall,
              ),
            ),
            IconButton(
              onPressed: onDismiss,
              icon: const Icon(Icons.close, size: 18),
              tooltip: context.copy('notice.close'),
            ),
          ],
        ),
      );
    }
    final String? body = noticeMessage(context, current);
    final message = Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: <Widget>[
        // Android announces a live region when its own label changes: the flag
        // goes with the texts, not with the card that holds the buttons too.
        Semantics(
          container: true,
          liveRegion: announced,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: <Widget>[
              Text(
                context.copy(current.titleKey, arguments: current.arguments),
                style: Theme.of(context).textTheme.titleSmall?.copyWith(
                  color: foreground,
                  fontWeight: FontWeight.w700,
                ),
              ),
              if (body != null) ...<Widget>[
                const SizedBox(height: 4),
                Text(
                  body,
                  style: Theme.of(
                    context,
                  ).textTheme.bodyMedium?.copyWith(color: foreground),
                ),
              ],
            ],
          ),
        ),
        if (current.supportReference case final String reference) ...<Widget>[
          const SizedBox(height: 10),
          Container(
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 7),
            decoration: BoxDecoration(
              color: foreground.withValues(alpha: 0.08),
              borderRadius: BorderRadius.circular(6),
            ),
            child: SelectableText(
              context.copy(
                'notice.diagnosticCode',
                arguments: <String, Object?>{'code': reference},
              ),
              style: FuzeVpnTheme.mono(fontSize: 12, color: foreground),
            ),
          ),
          TextButton.icon(
            key: const ValueKey('notice-copy-reference'),
            onPressed: () async {
              try {
                await Clipboard.setData(ClipboardData(text: reference));
              } catch (_) {
                // The selectable reference above remains the manual fallback.
              }
            },
            icon: Icon(Icons.copy_outlined, size: 16, color: foreground),
            label: Text(context.copy('action.copy')),
          ),
        ],
      ],
    );
    final icon = Icon(symbol, color: foreground, size: 22);
    final closeButton = SizedBox(
      width: 48,
      child: IconButton(
        tooltip: context.copy('notice.close'),
        onPressed: onDismiss,
        icon: Icon(Icons.close, color: foreground, size: 20),
      ),
    );
    return Card(
      color: background,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(8),
        side: BorderSide(color: foreground.withValues(alpha: 0.24)),
      ),
      child: Padding(
        padding: const EdgeInsetsDirectional.fromSTEB(16, 16, 8, 16),
        child: LayoutBuilder(
          builder: (context, constraints) {
            if (constraints.maxWidth < 360 &&
                MediaQuery.textScalerOf(context).scale(1) > 1.4) {
              return Column(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Row(children: [icon, const Spacer(), closeButton]),
                  const SizedBox(height: 8),
                  message,
                ],
              );
            }
            return Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Padding(padding: const EdgeInsets.only(top: 2), child: icon),
                const SizedBox(width: 12),
                Expanded(child: message),
                closeButton,
              ],
            );
          },
        ),
      ),
    );
  }
}
