part of 'app_controller.dart';

/// Why the last SmartDNS change was not made, or not as asked.
enum SmartDnsFailure {
  /// Refused, or its answer and the state read after it were lost; also an
  /// address that changed between its display and its authorization.
  save,

  /// The service could not establish the address: nothing can be authorized
  /// for the moment.
  temporarilyUnavailable,

  /// The chosen server no longer offers SmartDNS.
  nodeUnavailable,

  /// Too many changes in a minute.
  rateLimited,

  /// The request left through one of the service's servers: the VPN is on.
  vpn,

  /// The request left in IPv6.
  ipv4Required,

  /// A private, shared or reserved address.
  notPublic,

  /// Another subscribed account has authorized this address.
  taken,

  /// Three address changes were made in 24 hours.
  changeLimited,

  /// The network changed around the authorization: the authorized address is
  /// not the one that was shown.
  networkChanged,
}

/// The account's SmartDNS (contract v1): the state the server keeps for the
/// account, its authorized home address, and the server it chooses. The
/// service takes the address from the connection of the request, so it is
/// authorized on the home network with the VPN off. Nothing is stored on the
/// device or sent to native code. What is known belongs to one account
/// session (its lineage), as for the ad blocker; guests are not offered it.
extension VpnSmartDns on VpnAppController {
  SmartDnsApiRepository? get _smartDnsApi =>
      _api is SmartDnsApiRepository ? _api as SmartDnsApiRepository : null;

  /// The current session's state, or null when nothing was read for it.
  _SmartDnsState? get _smartDns {
    final _SmartDnsState? state = _smartDnsState;
    return state != null && _currentLineage(state.lineage) ? state : null;
  }

  /// A limited session (a guest) has no access to it, and a server without
  /// the route (404) does not offer it to this session.
  bool get _smartDnsSupported =>
      _smartDnsApi != null &&
      token != null &&
      profile?.canManageAccount == true &&
      _smartDns?.absent != true;

  /// The server's last answer; null until read.
  SmartDnsStatus? get smartDns => _smartDns?.status;

  /// The choice being saved, else the account's; null until read.
  String? get smartDnsChoice {
    final _SmartDnsState? state = _smartDns;
    return state?.pendingChoice ?? state?.status?.choice;
  }

  bool get smartDnsBusy => _smartDns?.busy ?? false;

  bool get smartDnsLoadFailed => _smartDns?.loadFailed ?? false;

  /// A change is being saved: no other one starts meanwhile.
  bool get smartDnsSaving => _smartDns?.saving ?? false;

  /// The last read failed because this network carries no IPv4 connection to
  /// the service, which the other requests do not need.
  bool get smartDnsWithoutIpv4 {
    final _SmartDnsState? state = _smartDns;
    return state != null && state.loadFailed && state.withoutIpv4;
  }

  /// Set by a change that was not made as asked, until the next one, a later
  /// read that succeeds or another opening of the page.
  SmartDnsFailure? get smartDnsFailure => _smartDns?.failure;

  /// [smartDnsFailure] comes from the choice of a server, not from the
  /// address.
  bool get smartDnsServerRefused {
    final _SmartDnsState? state = _smartDns;
    return state != null && state.failure != null && state.serverChange;
  }

  /// A tunnel is up, on its way, or may have outlived an error: a request may
  /// leave through a server of the service, whose address is not the home's.
  bool get smartDnsThroughVpn => !noTunnelForExclusions;

  /// The state was read while another app's VPN carried this app: its address
  /// may be the one of that VPN. Only said: that VPN may as well filter on
  /// the device and keep the network's address.
  bool get smartDnsThroughOtherVpn => _smartDns?.readThroughOtherVpn ?? false;

  /// The address an authorization would save, read outside the VPN; null
  /// while it is not known.
  String? get smartDnsCurrentIp {
    final _SmartDnsState? state = _smartDns;
    return state == null || state.readThroughVpn || smartDnsThroughVpn
        ? null
        : state.status?.currentIp;
  }

  /// Nothing was read yet for the current session, or the state was read
  /// through the VPN, which has stopped since: its address was a server's.
  bool get smartDnsNeedsLoad {
    if (!supportsSmartDns) return false;
    final _SmartDnsState? state = _smartDns;
    return state == null ||
        (state.readThroughVpn &&
            !smartDnsThroughVpn &&
            !state.busy &&
            !state.loadFailed);
  }

  /// Reads the state again once it was read for this session: the account
  /// screen is shown again, the app returns to the foreground on it, or the
  /// subscription changed. A change made elsewhere, or another network, then
  /// shows here. A read already under way may have left before that: this one
  /// follows it.
  Future<void> refreshSmartDns() async {
    final _SmartDnsState? state = _smartDns;
    if (!supportsSmartDns || state == null || state.refreshPending) return;
    state.refreshPending = true;
    while (state.reading != null) {
      await state.reading;
    }
    state.refreshPending = false;
    if (identical(state, _smartDns)) await loadSmartDns();
  }

  /// The account gained or lost its subscription (a purchase was confirmed, a
  /// term ended): what was read before says the opposite.
  void _smartDnsBillingChanged() {
    final _SmartDnsState? state = _smartDns;
    final bool? access = _billing.subscription?.hasAccess;
    if (_disposed ||
        state == null ||
        access == null ||
        access == state.access) {
      return;
    }
    final bool? before = state.access ?? state.status?.eligible;
    state.access = access;
    if (before == null || before == access) return;
    scheduleMicrotask(() {
      if (!_disposed) unawaited(refreshSmartDns());
    });
  }

  /// The page opens: the refusal of an earlier visit is over. Nothing is
  /// notified, as only that page shows it.
  void forgetSmartDnsFailure() => _smartDns?.failure = null;

  /// Reads the account's state; a failed read can be retried.
  Future<void> loadSmartDns() async {
    final SmartDnsApiRepository? api = _smartDnsApi;
    final SessionOperation operation = _sessionOperation;
    if (_disposed || api == null || !supportsSmartDns || !operation.isCurrent) {
      return;
    }
    final _SmartDnsState state =
        _smartDns ??
        (_smartDnsState = _SmartDnsState(
          operation.lineage,
          access: _billing.subscription?.hasAccess,
        ));
    if (state.absent || state.busy) return;
    final Completer<void> reading = Completer<void>();
    state.reading = reading.future;
    state.loadFailed = false;
    notifyListeners();
    try {
      if (await _readSmartDns(state, api, operation, keepOnFailure: true)) {
        // What a refusal said is about the state read before it.
        state.failure = null;
      }
    } finally {
      state.reading = null;
      reading.complete();
      if (!_disposed) notifyListeners();
    }
  }

  /// Authorizes the address shown as the current one ([smartDnsCurrentIp]).
  /// The state is read again first: should the network have changed since
  /// the address was shown, nothing is authorized and the new one shows. The
  /// service takes the address of the authorization itself: a network that
  /// changes between the two is only seen in the answer, which is then told.
  Future<void> authorizeSmartDnsIp() async {
    final String? shown = smartDnsCurrentIp;
    final String? before = _smartDns?.status?.ip;
    if (shown == null || shown == before) return;
    await _changeSmartDns(
      (SmartDnsApiRepository api, String token) async {
        final SmartDnsStatus fresh = await api.smartDns(token);
        return fresh.currentIp == shown && !smartDnsThroughVpn
            ? api.authorizeSmartDnsIp(token)
            : fresh;
      },
      begin: (_SmartDnsState state) => state.authorizingIp = true,
      applied: (SmartDnsStatus status) => status.ip == shown,
      otherwise: (SmartDnsStatus status) =>
          status.ip != null && (status.currentIpMatches || status.ip != before)
          ? SmartDnsFailure.networkChanged
          : SmartDnsFailure.save,
    );
  }

  /// Withdraws the authorized home address; the chosen server is kept.
  Future<void> removeSmartDnsIp() async {
    if (_smartDns?.status?.ip == null) return;
    await _changeSmartDns(
      (SmartDnsApiRepository api, String token) => api.removeSmartDnsIp(token),
      begin: (_SmartDnsState state) => state.removingIp = true,
      applied: (SmartDnsStatus status) => status.ip == null,
    );
  }

  /// Saves [node] ([SmartDnsStatus.defaultChoice] or a server identifier) as
  /// the account's server. The choice shows at once; a refusal puts back the
  /// account's and says so.
  Future<void> chooseSmartDnsNode(String node) async {
    if (_smartDns?.status?.choice == node) return;
    await _changeSmartDns(
      (SmartDnsApiRepository api, String token) =>
          api.chooseSmartDnsNode(token: token, node: node),
      begin: (_SmartDnsState state) => state.pendingChoice = node,
      applied: (SmartDnsStatus status) => status.choice == node,
    );
  }

  /// One change at a time, on a state that was read. A read under way ends
  /// first: a return to the app starts one, also behind a confirmation. When
  /// the answer of the change is lost, the server may hold it: the state is
  /// read again instead. [otherwise] says what an answer without the change
  /// means.
  Future<void> _changeSmartDns(
    Future<SmartDnsStatus> Function(SmartDnsApiRepository api, String token)
    request, {
    required void Function(_SmartDnsState state) begin,
    required bool Function(SmartDnsStatus status) applied,
    SmartDnsFailure Function(SmartDnsStatus status) otherwise = _notSaved,
  }) async {
    final SmartDnsApiRepository? api = _smartDnsApi;
    final _SmartDnsState? state = _smartDns;
    if (_disposed ||
        api == null ||
        state == null ||
        state.status == null ||
        state.absent ||
        state.saving) {
      return;
    }
    begin(state);
    state
      ..serverChange = state.pendingChoice != null
      ..failure = null;
    notifyListeners();
    try {
      while (state.reading != null) {
        await state.reading;
      }
      // The session may have ended with that read, or the state it read may
      // already be the one asked for.
      final SmartDnsStatus? current = state.status;
      if (_disposed ||
          !identical(state, _smartDns) ||
          state.absent ||
          current == null ||
          applied(current)) {
        return;
      }
      final _AccountSettingAnswer<SmartDnsStatus> answer = await _askSmartDns(
        state,
        _sessionOperation,
        (String token) => request(api, token),
      );
      if (answer.value case final SmartDnsStatus status) {
        if (!applied(status)) state.failure = otherwise(status);
      } else if (answer.smartDnsAbsent) {
        _withdrawSmartDns(state);
      } else if (answer.unconfirmed) {
        await _readSmartDns(
          state,
          api,
          _sessionOperation,
          keepOnFailure: false,
        );
        final SmartDnsStatus? status = state.status;
        if (status != null && !applied(status)) {
          state.failure = otherwise(status);
        }
      } else if (answer.failure case final ApiFailure failure) {
        await _refuseSmartDnsChange(state, api, failure);
      }
    } finally {
      state
        ..pendingChoice = null
        ..authorizingIp = false
        ..removingIp = false;
      if (!_disposed) notifyListeners();
    }
  }

  /// A change the server refused: the state shown is the one it kept, with
  /// what the refusal says of the account.
  Future<void> _refuseSmartDnsChange(
    _SmartDnsState state,
    SmartDnsApiRepository api,
    ApiFailure failure,
  ) async {
    switch (failure.code) {
      case 'smartdns_node_unavailable':
        // The servers on offer have changed: they are read again.
        await _readSmartDns(state, api, _sessionOperation, keepOnFailure: true);
        state.failure = SmartDnsFailure.nodeUnavailable;
      case 'smartdns_unavailable':
        state
          ..status = state.status?.copyWith(available: false)
          ..failure = SmartDnsFailure.save;
      case 'subscription_required':
        // The card says that no subscription is active.
        state.status = state.status?.copyWith(eligible: false);
      case 'smartdns_ip_change_limited':
        final int? wait = failure.retryAfterSeconds;
        state
          ..status = state.status?.copyWith(
            changesLeft: 0,
            nextChangeAt: wait == null
                ? null
                : DateTime.now().toUtc().add(Duration(seconds: wait)),
          )
          ..failure = SmartDnsFailure.changeLimited;
      case 'smartdns_ip_is_vpn':
        state.failure = SmartDnsFailure.vpn;
      case 'smartdns_ipv4_required':
        state.failure = SmartDnsFailure.ipv4Required;
      case 'smartdns_ip_not_public':
        state.failure = SmartDnsFailure.notPublic;
      case 'smartdns_ip_taken':
        state.failure = SmartDnsFailure.taken;
      case 'smartdns_ip_unverified':
        state.failure = SmartDnsFailure.temporarilyUnavailable;
      default:
        state.failure = failure.statusCode == 429
            ? SmartDnsFailure.rateLimited
            : SmartDnsFailure.save;
    }
  }

  static SmartDnsFailure _notSaved(SmartDnsStatus _) => SmartDnsFailure.save;

  /// Reads the server's state into [state], and whether it did. Unreadable
  /// after a change whose outcome is unknown ([keepOnFailure] false), no state
  /// is shown: the card waits for a read that succeeds.
  Future<bool> _readSmartDns(
    _SmartDnsState state,
    SmartDnsApiRepository api,
    SessionOperation operation, {
    required bool keepOnFailure,
  }) async {
    if (!operation.isCurrent || !identical(operation.lineage, state.lineage)) {
      return false;
    }
    final bool throughVpn = smartDnsThroughVpn;
    _AccountSettingAnswer<SmartDnsStatus> answer = await _askSmartDns(
      state,
      operation,
      api.smartDns,
    );
    var withoutIpv4 = false;
    if (!throughVpn &&
        answer.withoutIpv4Connection &&
        await _apiAnswersOtherwise()) {
      // Read once more: only a second failure is not a passing one.
      answer = await _askSmartDns(state, operation, api.smartDns);
      withoutIpv4 = answer.withoutIpv4Connection;
    }
    state.withoutIpv4 = withoutIpv4;
    if (answer.value != null) return true;
    if (answer.smartDnsAbsent) {
      _withdrawSmartDns(state);
    } else {
      if (!keepOnFailure) state.status = null;
      state.loadFailed = true;
    }
    return false;
  }

  /// Keep only the absence for this session. A pending change waiting for a
  /// read to finish still refers to the previous state and cannot proceed.
  void _withdrawSmartDns(_SmartDnsState state) {
    if (identical(state, _smartDns)) {
      _smartDnsState = _SmartDnsState(state.lineage, absent: true);
    }
  }

  /// Sends [request] and keeps the state it answers in [state], with the VPNs
  /// that may have carried it. This app's own one, before it or after it: either
  /// is enough for the address it came from not to be the network's. Another
  /// app's, after it only: just after this app's VPN stopped, Android may still
  /// route the app through the tunnel that is closing. The address of a VPN
  /// stopped meanwhile is not authorized: it is read again first.
  Future<_AccountSettingAnswer<SmartDnsStatus>> _askSmartDns(
    _SmartDnsState state,
    SessionOperation operation,
    Future<SmartDnsStatus> Function(String token) request,
  ) async {
    final bool throughVpn = smartDnsThroughVpn;
    final _AccountSettingAnswer<SmartDnsStatus> answer =
        await _accountSettingRequest(operation, request);
    if (answer.value case final SmartDnsStatus status) {
      final bool other = await _anotherVpnActive();
      state
        ..status = status
        ..readThroughVpn = throughVpn || smartDnsThroughVpn
        ..readThroughOtherVpn = other
        ..loadFailed = false;
    }
    return answer;
  }

  /// SmartDNS requests use IPv4 only: whether the service answers one that
  /// is free to use IPv6.
  Future<bool> _apiAnswersOtherwise() async {
    try {
      await _readLocations(
        check: () {
          if (_disposed) throw const SessionOperationCancelled();
        },
      );
      return true;
    } catch (_) {
      return false;
    }
  }
}

extension on _AccountSettingAnswer<SmartDnsStatus> {
  /// No route on this server, a closed account, or a session the service
  /// limits (a guest's): SmartDNS is not offered.
  bool get smartDnsAbsent =>
      absent ||
      (failure is ApiException && failure?.code == 'account_login_required');

  /// No connection was opened: no IPv4 address found, or none reached.
  bool get withoutIpv4Connection => switch (failure) {
    ApiNetworkException(stage: 'dns' || 'connect') => true,
    _ => false,
  };
}

/// What this app knows of SmartDNS during one account session.
class _SmartDnsState {
  _SmartDnsState(this.lineage, {this.access, this.absent = false});

  final Object lineage;

  /// Whether the subscription gave access, as last heard from billing.
  bool? access;

  /// The server's last answer.
  SmartDnsStatus? status;

  /// [status] was read while a tunnel could carry the request: its current
  /// address may be a server's.
  bool readThroughVpn = false;

  /// [status] was read while another app's VPN carried this app.
  bool readThroughOtherVpn = false;

  /// The server choice being saved.
  String? pendingChoice;
  bool authorizingIp = false;
  bool removingIp = false;

  /// The read under way, and whether another one waits for its end.
  Future<void>? reading;
  bool refreshPending = false;
  bool loadFailed = false;

  /// Why, when it is known: [VpnSmartDns.smartDnsWithoutIpv4].
  bool withoutIpv4 = false;
  SmartDnsFailure? failure;

  /// The last change, whose [failure] shows, was the choice of a server.
  bool serverChange = false;

  /// The server does not offer it to this session.
  final bool absent;

  bool get saving => pendingChoice != null || authorizingIp || removingIp;

  bool get busy => reading != null || saving;
}
