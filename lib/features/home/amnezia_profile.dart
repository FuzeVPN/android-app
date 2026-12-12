part of 'home_shell.dart';

/// Losing the capability must not silently replace an explicit protocol.
/// A running tunnel still has its own identity until it is stopped.
bool _amneziaSelectionUnavailable(VpnAppController controller) =>
    controller.selectedProtocol == VpnProtocol.amneziaWg &&
    !controller.isTunnelActive &&
    !controller.amneziaProposable;

class _RemoveAmneziaProfile extends StatelessWidget {
  const _RemoveAmneziaProfile({required this.controller});

  final VpnAppController controller;

  @override
  Widget build(BuildContext context) => Align(
    alignment: AlignmentDirectional.centerStart,
    child: TextButton.icon(
      key: const ValueKey('amnezia-remove-profile'),
      style: TextButton.styleFrom(
        foregroundColor: Theme.of(context).colorScheme.error,
      ),
      onPressed: controller.canRevokeAmneziaProfile
          ? () => _confirmAmneziaChange(context, controller, renew: false)
          : null,
      icon: const Icon(Icons.delete_outline),
      label: Text(context.copy('action.removeAmneziaProfile')),
    ),
  );
}

/// Consent applies only to the account, device, destination and consequences
/// shown when opening the dialog. Losing a second profile changes the scope
/// of removal from one profile to the whole logical device.
Future<void> _confirmAmneziaChange(
  BuildContext context,
  VpnAppController controller, {
  required bool renew,
}) async {
  final session = controller.sessionIdentity;
  final operation = controller.locationChangeSessionIdentity;
  final account = controller.profile?.userId;
  final device = controller.currentDeviceId;
  final location = controller.selectedLocation?.id;
  final onlyProfile = controller.amneziaOnlyProfile;
  if (session == null || account == null) return;
  final confirmed = await showDialog<bool>(
    context: context,
    builder: (context) {
      final scheme = Theme.of(context).colorScheme;
      void answer(bool confirmed) {
        if (ModalRoute.of(context)?.isCurrent == true) {
          Navigator.of(context).pop(confirmed);
        }
      }

      return AlertDialog(
        scrollable: true,
        icon: Icon(
          renew ? Icons.key : Icons.delete_outline,
          color: renew ? scheme.secondary : scheme.error,
        ),
        title: WholeWords(
          child: Text(
            context.copy(
              renew
                  ? 'connection.renewAmneziaTitle'
                  : 'connection.removeAmneziaTitle',
            ),
          ),
        ),
        content: WholeWords(
          child: Text(
            context.copy(
              renew
                  ? 'connection.renewAmneziaBody'
                  : onlyProfile
                  ? 'connection.removeOnlyAmneziaBody'
                  : 'connection.removeAmneziaBody',
            ),
          ),
        ),
        actions: [
          TextButton(
            key: const ValueKey('amnezia-change-cancel'),
            autofocus: true,
            onPressed: () => answer(false),
            child: WholeWords(child: Text(context.copy('action.cancel'))),
          ),
          FilledButton(
            key: const ValueKey('amnezia-change-confirm'),
            style: renew
                ? null
                : FilledButton.styleFrom(
                    backgroundColor: scheme.error,
                    foregroundColor: scheme.onError,
                  ),
            onPressed: () => answer(true),
            child: WholeWords(
              child: Text(
                context.copy(renew ? 'connection.connect' : 'action.remove'),
              ),
            ),
          ),
        ],
      );
    },
  );
  if (!context.mounted ||
      confirmed != true ||
      !identical(session, controller.sessionIdentity) ||
      !identical(operation, controller.locationChangeSessionIdentity) ||
      account != controller.profile?.userId ||
      device != controller.currentDeviceId ||
      location != controller.selectedLocation?.id) {
    return;
  }
  if (renew) {
    if (controller.selectedProtocol == VpnProtocol.amneziaWg &&
        controller.amneziaRenewalRequired &&
        controller.amneziaProposable &&
        controller.canSelectProtocol) {
      await controller.confirmAmneziaRenewal();
    }
  } else if (onlyProfile == controller.amneziaOnlyProfile &&
      controller.canRevokeAmneziaProfile) {
    await controller.revokeAmneziaProfile();
  }
}
