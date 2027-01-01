part of 'app_controller.dart';

/// The account's ad blocker (DNS filter contract v1): one choice kept by the
/// server for every device of the account, applied by the nodes' resolver
/// within seconds. Nothing is stored on the device or sent to native code,
/// and the tunnel never reconnects. What is known belongs to one account
/// session (its lineage): another admission reads the choice again, and so
/// does each return to the account screen ([refreshAdBlocker]).
extension VpnAdBlocker on VpnAppController {
  DnsFilterApiRepository? get _dnsFilterApi =>
      _api is DnsFilterApiRepository ? _api as DnsFilterApiRepository : null;

  /// The current session's state, or null when nothing was read for it.
  _AdBlockerState? get _adBlocker {
    final _AdBlockerState? state = _adBlockerState;
    return state != null && _currentLineage(state.lineage) ? state : null;
  }

  /// A server without the route (404) does not offer it to this session.
  bool get _adBlockerSupported =>
      _dnsFilterApi != null && token != null && _adBlocker?.absent != true;

  /// The switch: the choice being saved, else the account's; null until read.
  bool? get adBlocking {
    final _AdBlockerState? state = _adBlocker;
    return state?.pending ?? state?.settings?.adBlocking;
  }

  /// False while the service has turned the blocker off for everyone.
  bool get adBlockerAvailable => _adBlocker?.settings?.available ?? true;

  /// Android's Private DNS names a provider: with the VPN connected, the
  /// names may go to it and never reach the VPN servers, which filter them.
  /// Read at each connection and each display of the account screen.
  bool get adBlockerMayBeBypassed =>
      _privateDnsOnVpn &&
      isConnected &&
      adBlocking == true &&
      adBlockerAvailable;

  bool get adBlockerBusy => _adBlocker?.busy ?? false;

  bool get adBlockerLoadFailed => _adBlocker?.loadFailed ?? false;
  bool get adBlockerSaveFailed => _adBlocker?.unsaved != null;

  /// Nothing was read yet for the current session.
  bool get adBlockerNeedsLoad => supportsAdBlocker && _adBlocker == null;

  /// Reads the choice again once it was read for this session: the account
  /// screen is shown again, or the app returns to the foreground on it. A
  /// read already under way may predate a change made on another device.
  /// Coalesce returns during that read into one follow-up for this session.
  Future<void> refreshAdBlocker() async {
    final _AdBlockerState? state = _adBlocker;
    if (!supportsAdBlocker || state == null || state.refreshPending) return;
    state.refreshPending = true;
    while (state.reading != null) {
      await state.reading!.future;
    }
    state.refreshPending = false;
    if (identical(state, _adBlocker) && !state.absent) await loadAdBlocker();
  }

  Future<void> _readPrivateDns() async {
    final Object tunnel = _tunnel;
    if (_disposed || tunnel is! PrivateDnsProbe) return;
    bool provider;
    try {
      provider = await tunnel.privateDnsProviderOnVpn();
    } catch (_) {
      // Unknown: nothing is said.
      provider = false;
    }
    if (_disposed || provider == _privateDnsOnVpn) return;
    _privateDnsOnVpn = provider;
    notifyListeners();
  }

  /// Reads the account's choice; a failed read can be retried.
  Future<void> loadAdBlocker() async {
    final DnsFilterApiRepository? api = _dnsFilterApi;
    final SessionOperation operation = _sessionOperation;
    if (_disposed || api == null || token == null || !operation.isCurrent) {
      return;
    }
    unawaited(_readPrivateDns());
    final _AdBlockerState state =
        _adBlocker ?? (_adBlockerState = _AdBlockerState(operation.lineage));
    if (state.absent || state.busy) return;
    state.reading = Completer<void>();
    state.loadFailed = false;
    notifyListeners();
    try {
      final _AccountSettingAnswer<DnsFilterSettings> answer =
          await _accountSettingRequest(operation, api.dnsFilter);
      if (answer.value case final DnsFilterSettings settings) {
        state.settings = settings;
        // The account now holds the choice that could not be saved.
        if (settings.adBlocking == state.unsaved) state.unsaved = null;
      } else if (answer.absent) {
        state.absent = true;
      } else {
        state.loadFailed = true;
      }
    } finally {
      state.finishRequest();
      if (!_disposed) notifyListeners();
    }
  }

  /// Saves [enabled] for the account. The switch shows it at once; a refusal
  /// puts back the account's choice and says so, as does an answer holding
  /// the other choice. When the answer is lost, the server may hold the new
  /// choice: it is read again instead.
  Future<void> setAdBlocking(bool enabled) async {
    final DnsFilterApiRepository? api = _dnsFilterApi;
    final SessionOperation operation = _sessionOperation;
    final _AdBlockerState? state = _adBlocker;
    final DnsFilterSettings? saved = state?.settings;
    if (_disposed ||
        api == null ||
        state == null ||
        saved == null ||
        state.busy ||
        saved.adBlocking == enabled) {
      return;
    }
    state.pending = enabled;
    state.unsaved = null;
    notifyListeners();
    try {
      final _AccountSettingAnswer<DnsFilterSettings> answer =
          await _accountSettingRequest(
            operation,
            (String token) =>
                api.updateDnsFilter(token: token, adBlocking: enabled),
          );
      if (answer.value case final DnsFilterSettings settings) {
        state
          ..settings = settings
          ..loadFailed = false
          ..unsaved = settings.adBlocking == enabled ? null : enabled;
      } else if (answer.absent) {
        state.absent = true;
      } else if (answer.unconfirmed) {
        state.reading = Completer<void>();
        await _readAfterUnconfirmedSave(state, api, enabled);
      } else {
        state.unsaved = enabled;
      }
    } finally {
      state.finishRequest();
      if (!_disposed) notifyListeners();
    }
  }

  /// The server's choice after a save whose answer was lost. Unreadable too,
  /// neither choice is shown: the switch waits for a read that succeeds.
  Future<void> _readAfterUnconfirmedSave(
    _AdBlockerState state,
    DnsFilterApiRepository api,
    bool requested,
  ) async {
    // A guest token renewal may have replaced the operation, not the lineage.
    final SessionOperation operation = _sessionOperation;
    if (!operation.isCurrent || !identical(operation.lineage, state.lineage)) {
      return;
    }
    final _AccountSettingAnswer<DnsFilterSettings> answer =
        await _accountSettingRequest(operation, api.dnsFilter);
    if (answer.value case final DnsFilterSettings settings) {
      state
        ..settings = settings
        ..loadFailed = false
        ..unsaved = settings.adBlocking == requested ? null : requested;
    } else if (answer.absent) {
      state.absent = true;
    } else {
      state
        ..settings = null
        ..loadFailed = true;
    }
  }
}

/// What this app knows of the ad blocker during one account session.
class _AdBlockerState {
  _AdBlockerState(this.lineage);

  final Object lineage;

  /// The server's last answer.
  DnsFilterSettings? settings;

  /// The choice being saved.
  bool? pending;

  /// A regular read or the one that follows a lost save response.
  Completer<void>? reading;
  bool get busy => reading != null || pending != null;
  bool refreshPending = false;
  bool loadFailed = false;

  /// A queued refresh can only start once the save has released the switch.
  void finishRequest() {
    pending = null;
    final completed = reading;
    reading = null;
    completed?.complete();
  }

  /// The last choice, when the account did not keep it.
  bool? unsaved;

  /// The server has no such route: nothing is offered for this session.
  bool absent = false;
}
