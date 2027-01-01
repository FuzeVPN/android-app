part of 'home_shell.dart';

/// The account's SmartDNS, under the ad blocker: what the account has
/// authorized, and the way to [SmartDnsPage]. Read when it first shows in a
/// session, then again at each return to the account screen (HomeShell).
class _SmartDnsCard extends StatelessWidget {
  const _SmartDnsCard({required this.controller});

  final VpnAppController controller;

  @override
  Widget build(BuildContext context) {
    if (controller.smartDnsNeedsLoad) {
      WidgetsBinding.instance.addPostFrameCallback(
        (_) => controller.loadSmartDns(),
      );
    }
    final ThemeData theme = Theme.of(context);
    final SmartDnsStatus? state = controller.smartDns;
    final bool failed = controller.smartDnsLoadFailed;
    final String? status = failed
        ? _smartDnsLoadFailure(context, controller)
        : state == null
        ? null
        : !state.available
        ? context.copy('adBlocker.unavailable')
        : !state.eligible
        ? context.copy('billing.inactive')
        : state.ip == null
        ? context.copy('smartDns.noIp')
        : '${context.copy('smartDns.authorized')} · ${state.ip}';
    return Card(
      key: const ValueKey('smart-dns'),
      clipBehavior: Clip.antiAlias,
      child: ListTile(
        key: const ValueKey('smart-dns-open'),
        contentPadding: const EdgeInsets.symmetric(horizontal: 20, vertical: 6),
        minVerticalPadding: 16,
        leading: MediaQuery.textScalerOf(context).scale(16) > 24
            ? null
            : const _AccountIcon(icon: Icons.dns_outlined),
        title: Text(context.copy('smartDns.title')),
        subtitle: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: <Widget>[
            Text(context.copy('smartDns.description')),
            if (status != null)
              Padding(
                padding: const EdgeInsets.only(top: 6),
                child: Text(
                  status,
                  key: const ValueKey('smart-dns-status'),
                  style: failed
                      ? TextStyle(color: theme.colorScheme.error)
                      : null,
                ),
              ),
          ],
        ),
        trailing: const Icon(Icons.chevron_right),
        onTap: () => Navigator.of(context).push<void>(
          MaterialPageRoute<void>(
            builder: (_) => SmartDnsPage(controller: controller),
          ),
        ),
      ),
    );
  }
}

/// Why the state could not be read, on the account card and on the page.
String _smartDnsLoadFailure(
  BuildContext context,
  VpnAppController controller,
) => context.copy(
  controller.smartDnsWithoutIpv4
      ? 'smartDns.ipv4Required'
      : 'adBlocker.loadFailed',
);

/// SmartDNS for the home's devices that cannot run a VPN: the address the
/// account authorizes, the DNS addresses to enter on those devices, and the
/// server that answers them. The service authorizes the address a request
/// comes from, so this is done on the home network with the VPN off.
class SmartDnsPage extends StatefulWidget {
  const SmartDnsPage({super.key, required this.controller});

  final VpnAppController controller;

  @override
  State<SmartDnsPage> createState() => _SmartDnsPageState();
}

class _SmartDnsPageState extends State<SmartDnsPage> {
  // Waits for the moment the service allows another change of address.
  Timer? _nextChange;
  DateTime? _nextChangeAt;

  @override
  void initState() {
    super.initState();
    widget.controller.forgetSmartDnsFailure();
    // The network may have changed since the account screen read the state.
    // Read after this frame: the controller notifies the page being built.
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) unawaited(widget.controller.loadSmartDns());
    });
  }

  @override
  void dispose() {
    _nextChange?.cancel();
    super.dispose();
  }

  /// With no change left, reads the state again once the next one is allowed:
  /// the button then comes back by itself. Still none by this device's clock,
  /// which may be ahead, it asks again every minute. A read that failed is
  /// left to its own button.
  void _awaitNextChange(SmartDnsStatus? state) {
    final DateTime? at =
        state?.changesLeft == 0 && !widget.controller.smartDnsLoadFailed
        ? state?.nextChangeAt
        : null;
    if (at == _nextChangeAt && (_nextChange?.isActive ?? at == null)) return;
    _nextChange?.cancel();
    _nextChange = null;
    _nextChangeAt = at;
    if (at == null) return;
    final Duration left = at.difference(DateTime.now());
    _nextChange = Timer(
      left.isNegative
          ? const Duration(minutes: 1)
          : left + const Duration(seconds: 1),
      () {
        // Not behind another app: the return reads it, and waits again.
        final AppLifecycleState? app = WidgetsBinding.instance.lifecycleState;
        if (app == AppLifecycleState.hidden ||
            app == AppLifecycleState.paused) {
          return;
        }
        unawaited(widget.controller.loadSmartDns());
      },
    );
  }

  Future<void> _remove() async {
    // No other change starts while one is saved: nothing to confirm then.
    final VpnAppController controller = widget.controller;
    if (controller.smartDnsSaving || !controller.supportsSmartDns) return;
    final bool? confirm = await showDialog<bool>(
      context: context,
      builder: (BuildContext context) => ListenableBuilder(
        listenable: controller,
        builder: (BuildContext context, Widget? dialog) {
          if (controller.supportsSmartDns) return dialog!;
          // A refresh behind the question withdrew the service. Dismiss
          // just this dialog, even if a different route is now on top.
          final ModalRoute<Object?>? route = ModalRoute.of(context);
          WidgetsBinding.instance.addPostFrameCallback((_) {
            if (route != null && route.isActive) {
              route.navigator?.removeRoute(route);
            }
          });
          return const SizedBox.shrink();
        },
        child: AlertDialog(
          key: const ValueKey('smart-dns-remove-dialog'),
          scrollable: true,
          icon: Icon(
            Icons.dns_outlined,
            color: Theme.of(context).colorScheme.error,
          ),
          title: WholeWords(child: Text(context.copy('smartDns.title'))),
          content: WholeWords(
            child: Text(context.copy('smartDns.removeConfirm')),
          ),
          actions: <Widget>[
            TextButton(
              onPressed: () => Navigator.of(context).pop(false),
              child: WholeWords(child: Text(context.copy('action.cancel'))),
            ),
            FilledButton(
              key: const ValueKey('smart-dns-remove-confirm'),
              style: FilledButton.styleFrom(
                backgroundColor: Theme.of(context).colorScheme.error,
                foregroundColor: Theme.of(context).colorScheme.onError,
              ),
              onPressed: () => Navigator.of(context).pop(true),
              child: WholeWords(child: Text(context.copy('action.remove'))),
            ),
          ],
        ),
      ),
    );
    if (confirm != true || !mounted || !controller.supportsSmartDns) return;
    await controller.removeSmartDnsIp();
  }

  String? _failure(
    BuildContext context,
  ) => switch (widget.controller.smartDnsFailure) {
    null => null,
    SmartDnsFailure.save => context.copy('adBlocker.saveFailed'),
    SmartDnsFailure.temporarilyUnavailable ||
    SmartDnsFailure.rateLimited => context.copy('notice.retryLater'),
    SmartDnsFailure.nodeUnavailable => context.copy('smartDns.nodeUnavailable'),
    SmartDnsFailure.vpn => context.copy('smartDns.vpnOn'),
    SmartDnsFailure.ipv4Required => context.copy('smartDns.ipv4Required'),
    SmartDnsFailure.notPublic => context.copy('smartDns.notPublic'),
    SmartDnsFailure.taken => context.copy('smartDns.taken'),
    SmartDnsFailure.changeLimited => context.copy('smartDns.changeLimited'),
    SmartDnsFailure.networkChanged => context.copy('smartDns.networkChanged'),
  };

  @override
  Widget build(BuildContext context) => AnimatedBuilder(
    animation: widget.controller,
    builder: (BuildContext context, _) {
      final VpnAppController controller = widget.controller;
      if (controller.smartDnsNeedsLoad) {
        WidgetsBinding.instance.addPostFrameCallback(
          (_) => controller.loadSmartDns(),
        );
      }
      final SmartDnsStatus? state = controller.smartDns;
      _awaitNextChange(state);
      final String? failure = _failure(context);
      // That of an address is said beside its buttons. The servers are a list,
      // longer than what is left of the screen under the one just chosen.
      final bool serverRefused = controller.smartDnsServerRefused;
      return Scaffold(
        key: const ValueKey('smart-dns-page'),
        appBar: AppBar(
          title: Text(context.copy('smartDns.title')),
          bottom: PreferredSize(
            preferredSize: const Size.fromHeight(4),
            child: controller.smartDnsBusy
                ? const LinearProgressIndicator(
                    key: ValueKey('smart-dns-progress'),
                  )
                : const SizedBox(height: 4),
          ),
        ),
        body: SafeArea(
          top: false,
          child: _PageBody(
            errors: <Widget>[
              if (serverRefused)
                _PageError(
                  key: const ValueKey('smart-dns-node-failure'),
                  of: context.copy('locations.servers'),
                  text: failure!,
                ),
            ],
            children: <Widget>[
              _SmartDnsRemoteStop(
                key: const ValueKey('smart-dns-description'),
                child: Text(
                  context.copy('smartDns.description'),
                  style: Theme.of(context).textTheme.bodyLarge,
                ),
              ),
              const SizedBox(height: 16),
              if (controller.smartDnsLoadFailed) ...<Widget>[
                _SmartDnsError(
                  key: const ValueKey('smart-dns-load-failed'),
                  text: _smartDnsLoadFailure(context, controller),
                  action: TextButton(
                    key: const ValueKey('smart-dns-retry'),
                    onPressed: controller.loadSmartDns,
                    child: Text(context.copy('action.retry')),
                  ),
                ),
                const SizedBox(height: 16),
              ],
              if (!controller.supportsSmartDns)
                _SmartDnsNote(
                  key: const ValueKey('smart-dns-unavailable'),
                  icon: Icons.info_outline,
                  text: context.copy(
                    'connection.unavailable',
                    arguments: {'protocol': context.copy('smartDns.title')},
                  ),
                )
              else if (state == null) ...<Widget>[
                if (controller.smartDnsBusy)
                  const Padding(
                    padding: EdgeInsets.all(24),
                    child: Center(child: CircularProgressIndicator()),
                  ),
              ] else ...<Widget>[
                if (!state.available || !state.eligible) ...<Widget>[
                  _SmartDnsNote(
                    key: const ValueKey('smart-dns-inactive'),
                    icon: Icons.info_outline,
                    text: context.copy(
                      state.available
                          ? 'billing.inactive'
                          : 'adBlocker.unavailable',
                    ),
                  ),
                  const SizedBox(height: 16),
                ],
                _SmartDnsAddressCard(
                  controller: controller,
                  state: state,
                  failure: serverRefused ? null : failure,
                  onAuthorize: controller.authorizeSmartDnsIp,
                  onRemove: _remove,
                ),
                if (state.dnsServers.isNotEmpty) ...<Widget>[
                  const SizedBox(height: 12),
                  _SmartDnsRemoteStop(
                    key: const ValueKey('smart-dns-servers-stop'),
                    child: _SmartDnsServersCard(servers: state.dnsServers),
                  ),
                ],
                if (state.nodes.isNotEmpty) ...<Widget>[
                  const SizedBox(height: 12),
                  _SmartDnsNodeCard(
                    controller: controller,
                    state: state,
                    onChoose: controller.chooseSmartDnsNode,
                  ),
                ],
                if (state.services.isNotEmpty) ...<Widget>[
                  const SizedBox(height: 12),
                  _SmartDnsRemoteStop(
                    key: const ValueKey('smart-dns-services-stop'),
                    child: _SmartDnsServicesCard(services: state.services),
                  ),
                ],
              ],
            ],
          ),
        ),
      );
    },
  );
}

/// The authorized home address, and the one of the network in use.
class _SmartDnsAddressCard extends StatelessWidget {
  const _SmartDnsAddressCard({
    required this.controller,
    required this.state,
    required this.failure,
    required this.onAuthorize,
    required this.onRemove,
  });

  final VpnAppController controller;
  final SmartDnsStatus state;
  final String? failure;
  final VoidCallback onAuthorize;
  final VoidCallback onRemove;

  @override
  Widget build(BuildContext context) {
    final ThemeData theme = Theme.of(context);
    final String? authorized = state.ip;
    final String? current = controller.smartDnsCurrentIp;
    // On a TV, still enabled while the state is read or saved: a change
    // pressed meanwhile follows the read, or is ignored during another one.
    final bool ready =
        DeviceProfile.of(context).television || !controller.smartDnsBusy;
    final bool enabled = state.available && state.eligible && ready;
    final bool limited = state.changesLeft == 0;
    final DateTime? nextChangeAt = state.nextChangeAt;
    final Widget? otherVpn = controller.smartDnsThroughOtherVpn
        ? Padding(
            padding: const EdgeInsets.only(top: 12),
            child: _SmartDnsNote(
              key: const ValueKey('smart-dns-other-vpn'),
              icon: Icons.vpn_lock_outlined,
              text: context.copy('smartDns.otherVpn'),
            ),
          )
        : null;
    return Card(
      key: const ValueKey('smart-dns-address'),
      child: Padding(
        padding: const EdgeInsets.all(20),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: <Widget>[
            _SmartDnsLabel(context.copy('smartDns.authorized')),
            if (authorized == null)
              Text(
                context.copy('smartDns.noIp'),
                key: const ValueKey('smart-dns-no-ip'),
                style: theme.textTheme.titleMedium,
              )
            else
              _SmartDnsValue(
                authorized,
                key: const ValueKey('smart-dns-authorized-ip'),
              ),
            const SizedBox(height: 16),
            if (controller.smartDnsThroughVpn)
              _SmartDnsNote(
                key: const ValueKey('smart-dns-vpn-on'),
                icon: Icons.vpn_lock_outlined,
                text: context.copy('smartDns.vpnOn'),
              )
            else if (state.currentIpIsIpv6)
              _SmartDnsNote(
                key: const ValueKey('smart-dns-ipv6'),
                icon: Icons.info_outline,
                text: context.copy('smartDns.ipv4Required'),
              )
            else if (current == null) ...<Widget>[
              // Being read again once the tunnel has stopped, or the service
              // could not establish the address for the moment.
              if (!controller.smartDnsBusy)
                _SmartDnsNote(
                  key: const ValueKey('smart-dns-current-unknown'),
                  icon: Icons.info_outline,
                  text: context.copy('adBlocker.unavailable'),
                ),
            ] else if (current == authorized) ...<Widget>[
              _SmartDnsNote(
                key: const ValueKey('smart-dns-matches'),
                icon: Icons.check_circle_outline,
                text: context.copy('smartDns.matches'),
              ),
              ?otherVpn,
            ] else ...<Widget>[
              _SmartDnsLabel(context.copy('smartDns.current')),
              _SmartDnsValue(
                current,
                key: const ValueKey('smart-dns-current-ip'),
              ),
              ?otherVpn,
              const SizedBox(height: 16),
              FilledButton(
                key: const ValueKey('smart-dns-authorize'),
                onPressed: enabled && !limited ? onAuthorize : null,
                child: WholeWords(
                  child: Text(
                    context.copy(
                      authorized == null
                          ? 'smartDns.allow'
                          : 'smartDns.replace',
                    ),
                    textAlign: TextAlign.center,
                  ),
                ),
              ),
              // A refused change already says that the limit is reached.
              if (controller.smartDnsFailure !=
                  SmartDnsFailure.changeLimited) ...<Widget>[
                const SizedBox(height: 12),
                Text(
                  context.copy(
                    limited ? 'smartDns.changeLimited' : 'smartDns.homeHint',
                  ),
                  key: ValueKey(
                    limited ? 'smart-dns-limited' : 'smart-dns-home-hint',
                  ),
                  style: theme.textTheme.bodySmall?.copyWith(
                    color: theme.colorScheme.onSurfaceVariant,
                  ),
                ),
              ],
            ],
            if (failure case final String failure) ...<Widget>[
              const SizedBox(height: 12),
              _SmartDnsError(
                key: const ValueKey('smart-dns-address-failure'),
                text: failure,
              ),
            ],
            if (limited &&
                current != null &&
                current != authorized &&
                nextChangeAt != null &&
                nextChangeAt.isAfter(DateTime.now())) ...<Widget>[
              const SizedBox(height: 8),
              Text(
                context.copy(
                  'smartDns.nextChange',
                  arguments: <String, Object?>{
                    'date': AppFormats.dayAndTime(context, nextChangeAt),
                  },
                ),
                key: const ValueKey('smart-dns-next-change'),
                style: theme.textTheme.bodySmall?.copyWith(
                  color: theme.colorScheme.onSurfaceVariant,
                ),
              ),
            ],
            if (authorized != null) ...<Widget>[
              Divider(height: 32, color: theme.colorScheme.outlineVariant),
              // As wide as the other controls of the page: a remote's down
              // arrow goes to the nearest control on the same vertical line,
              // and would skip a button set to one side.
              OutlinedButton.icon(
                key: const ValueKey('smart-dns-remove'),
                style: OutlinedButton.styleFrom(
                  foregroundColor: theme.colorScheme.error,
                ),
                onPressed: ready ? onRemove : null,
                icon: MediaQuery.textScalerOf(context).scale(16) > 24
                    ? null
                    : const Icon(Icons.delete_outline),
                label: Text(
                  context.copy('action.remove'),
                  textAlign: TextAlign.center,
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

/// The DNS addresses to enter on the home's devices.
class _SmartDnsServersCard extends StatefulWidget {
  const _SmartDnsServersCard({required this.servers});

  final List<String> servers;

  @override
  State<_SmartDnsServersCard> createState() => _SmartDnsServersCardState();
}

class _SmartDnsServersCardState extends State<_SmartDnsServersCard> {
  // The last address asked for, and whether the clipboard took it.
  String? _asked;
  bool _copied = false;

  Future<void> _copy(String server) async {
    bool copied;
    try {
      await Clipboard.setData(ClipboardData(text: server));
      copied = true;
    } on Exception {
      copied = false;
    }
    if (!mounted) return;
    setState(() {
      _asked = server;
      _copied = copied;
    });
  }

  @override
  Widget build(BuildContext context) {
    final ThemeData theme = Theme.of(context);
    final String? asked = widget.servers.contains(_asked) ? _asked : null;
    return Card(
      key: const ValueKey('smart-dns-servers'),
      child: Padding(
        padding: const EdgeInsetsDirectional.fromSTEB(20, 20, 8, 12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: <Widget>[
            Padding(
              padding: const EdgeInsetsDirectional.only(end: 12, bottom: 8),
              child: Text(context.copy('smartDns.setup')),
            ),
            for (final String server in widget.servers)
              _SmartDnsServer(
                address: server,
                copied: _copied && server == asked,
                onCopy: () => _copy(server),
              ),
            // Said to a screen reader, which the icon alone tells nothing.
            if (asked != null)
              Padding(
                padding: const EdgeInsetsDirectional.only(
                  top: 4,
                  end: 12,
                  bottom: 8,
                ),
                child: Semantics(
                  container: true,
                  liveRegion: true,
                  child: Text(
                    _copied
                        ? context.copy(
                            'smartDns.copied',
                            arguments: <String, Object?>{'address': asked},
                          )
                        : context.copy('smartDns.copyFailed'),
                    key: const ValueKey('smart-dns-copy-result'),
                    style: theme.textTheme.bodySmall?.copyWith(
                      color: _copied
                          ? theme.colorScheme.onSurfaceVariant
                          : theme.colorScheme.error,
                    ),
                  ),
                ),
              ),
          ],
        ),
      ),
    );
  }
}

class _SmartDnsServer extends StatelessWidget {
  const _SmartDnsServer({
    required this.address,
    required this.copied,
    required this.onCopy,
  });

  final String address;
  final bool copied;
  final VoidCallback onCopy;

  @override
  Widget build(BuildContext context) => Row(
    children: <Widget>[
      Expanded(
        child: _SmartDnsValue(
          address,
          key: ValueKey('smart-dns-server-$address'),
        ),
      ),
      // A TV has nowhere to paste it; the row keeps the height of a button.
      if (DeviceProfile.of(context).television)
        const SizedBox(height: 48, width: 12)
      else
        IconButton(
          key: ValueKey('smart-dns-copy-$address'),
          tooltip: context.copy('action.copy'),
          onPressed: onCopy,
          constraints: const BoxConstraints(minWidth: 48, minHeight: 48),
          icon: Icon(copied ? Icons.check : Icons.copy_outlined),
        ),
    ],
  );
}

/// The server that answers the home's devices: the service's own choice, or
/// one of those on offer.
class _SmartDnsNodeCard extends StatelessWidget {
  const _SmartDnsNodeCard({
    required this.controller,
    required this.state,
    required this.onChoose,
  });

  final VpnAppController controller;
  final SmartDnsStatus state;
  final ValueChanged<String> onChoose;

  @override
  Widget build(BuildContext context) {
    final ThemeData theme = Theme.of(context);
    final String? choice = controller.smartDnsChoice;
    // Still enabled while a choice is saved: one made meanwhile is ignored.
    final bool enabled = state.available && state.eligible;
    Widget option({
      required String id,
      required Widget leading,
      required String title,
      String? subtitle,
    }) => Semantics(
      inMutuallyExclusiveGroup: true,
      checked: choice == id,
      child: ListTile(
        key: ValueKey('smart-dns-node-$id'),
        contentPadding: EdgeInsets.zero,
        minVerticalPadding: 14,
        leading: SizedBox(width: 32, child: Center(child: leading)),
        title: Text(title),
        subtitle: subtitle == null ? null : Text(subtitle),
        trailing: choice == id ? const Icon(Icons.check_circle) : null,
        selected: choice == id,
        enabled: enabled,
        onTap: () => onChoose(id),
      ),
    );
    // The rows keep the card's inner margin, as the buttons of the address
    // card do: the remote then reaches every control from top to bottom.
    return Card(
      key: const ValueKey('smart-dns-nodes'),
      child: Padding(
        padding: const EdgeInsets.fromLTRB(20, 20, 20, 12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: <Widget>[
            Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: Semantics(
                header: true,
                child: Text(
                  context.copy('locations.servers'),
                  style: theme.textTheme.titleSmall,
                ),
              ),
            ),
            option(
              id: SmartDnsStatus.defaultChoice,
              leading: const Icon(Icons.auto_awesome_outlined),
              title: context.copy('connection.protocolAutomatic'),
              subtitle: state.defaultNode?.displayName,
            ),
            for (final SmartDnsNode node in state.nodes)
              option(
                id: node.id,
                leading: CountryFlag(countryCode: node.countryCode),
                title: node.displayName,
              ),
            if (state.fallback)
              Padding(
                padding: const EdgeInsets.only(top: 8),
                child: _SmartDnsNote(
                  key: const ValueKey('smart-dns-fallback'),
                  icon: Icons.info_outline,
                  text: context.copy('smartDns.fallback'),
                ),
              ),
          ],
        ),
      ),
    );
  }
}

class _SmartDnsServicesCard extends StatelessWidget {
  const _SmartDnsServicesCard({required this.services});

  final List<String> services;

  @override
  Widget build(BuildContext context) {
    final ThemeData theme = Theme.of(context);
    return Card(
      key: const ValueKey('smart-dns-services'),
      child: Padding(
        padding: const EdgeInsets.all(20),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: <Widget>[
            Semantics(
              header: true,
              child: Text(
                context.copy('smartDns.services'),
                style: theme.textTheme.titleSmall,
              ),
            ),
            const SizedBox(height: 12),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: <Widget>[
                for (final String service in services)
                  Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 10,
                      vertical: 6,
                    ),
                    decoration: BoxDecoration(
                      color: theme.colorScheme.surfaceContainerLow,
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(
                        color: theme.colorScheme.outlineVariant,
                      ),
                    ),
                    child: Text(service, style: theme.textTheme.labelLarge),
                  ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

/// A block with nothing to press. A TV scrolls only to what takes the focus,
/// and the remote only reaches what the list has laid out around the screen:
/// it stops on each such block, so the top of the page comes back and what
/// follows the last server shows.
class _SmartDnsRemoteStop extends StatelessWidget {
  const _SmartDnsRemoteStop({super.key, required this.child});

  final Widget child;

  @override
  Widget build(BuildContext context) =>
      DeviceProfile.of(context).television ? Focus(child: child) : child;
}

class _SmartDnsLabel extends StatelessWidget {
  const _SmartDnsLabel(this.text);

  final String text;

  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.only(bottom: 4),
    child: Text(
      text,
      style: Theme.of(context).textTheme.labelMedium?.copyWith(
        color: Theme.of(context).colorScheme.onSurfaceVariant,
      ),
    ),
  );
}

/// An IP address: left to right in every language.
class _SmartDnsValue extends StatelessWidget {
  const _SmartDnsValue(this.address, {super.key});

  final String address;

  @override
  Widget build(BuildContext context) => Align(
    alignment: AlignmentDirectional.centerStart,
    child: Text(
      address,
      textDirection: TextDirection.ltr,
      style: FuzeVpnTheme.mono(
        fontSize: Theme.of(context).textTheme.titleMedium?.fontSize,
        color: Theme.of(context).colorScheme.onSurface,
      ),
    ),
  );
}

class _SmartDnsNote extends StatelessWidget {
  const _SmartDnsNote({super.key, required this.icon, required this.text});

  final IconData icon;
  final String text;

  @override
  Widget build(BuildContext context) {
    final ThemeData theme = Theme.of(context);
    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: <Widget>[
        Icon(icon, size: 20, color: theme.colorScheme.onSurfaceVariant),
        const SizedBox(width: 10),
        Expanded(child: Text(text)),
      ],
    );
  }
}

class _SmartDnsError extends StatelessWidget {
  const _SmartDnsError({super.key, required this.text, this.action});

  final String text;
  final Widget? action;

  @override
  Widget build(BuildContext context) => Semantics(
    // Its own node: merged into the card's, the whole card would be read.
    container: true,
    liveRegion: true,
    child: Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: <Widget>[
        Text(
          text,
          style: TextStyle(color: Theme.of(context).colorScheme.error),
        ),
        ?action,
      ],
    ),
  );
}
