part of 'app_controller.dart';

/// Diagnostics observe the application. No method here mutates VPN state,
/// restores credentials, probes a remote host or weakens system protection.
extension VpnDiagnostics on VpnAppController {
  bool get automaticDiagnostics => _diagnostics?.automaticConsent ?? false;
  bool get diagnosticsBusy => _diagnosticWork.busy;
  DiagnosticReport? get diagnosticReport => _diagnostics?.preparedReport;
  DiagnosticStatus get diagnosticStatus =>
      _diagnostics?.status ?? DiagnosticStatus.idle;
  DiagnosticReceipt? get diagnosticReceipt => _diagnostics?.lastReceipt;
  bool get diagnosticCanRetry => _diagnostics?.canRetry ?? false;

  /// The service takes the reports of an account only: those of a guest, or of
  /// a phone whose guest became an account elsewhere, stay on this device.
  bool get canSendDiagnostics => isSignedIn && !_limitedSession;
  bool get canExportDiagnosticReport =>
      diagnosticReport != null && _diagnosticPlatform != null;

  /// The native picker accepts one export at a time; a second request is
  /// ignored until the first one has completed.
  bool get diagnosticExporting => _diagnosticWork.exporting;

  DiagnosticPlatformGateway? get _diagnosticPlatform => switch (_tunnel) {
    final DiagnosticPlatformGateway gateway => gateway,
    _ => null,
  };

  void _syncDiagnosticSession() {
    if (_diagnostics == null) return;
    final session = _session;
    if (session == null ||
        !isSignedIn ||
        sessionTermination != null ||
        !_sessionLive(session)) {
      _diagnostics.setSession();
      return;
    }
    final userId = profile!.userId;
    _diagnostics.setSession(
      accountId: userId,
      token: canSendDiagnostics ? session.accessToken : null,
      // The device clock cannot judge a session it already places in the
      // past (C4-04), nor one whose access is renewed before each send.
      expiresAt:
          identical(session, _clockAheadSession) || _outlivesItsAccess(session)
          ? null
          : session.expiresAt,
    );
    // Wait for the account verified by /me. Any admission or explicit
    // toggle supersedes the stored opt-in.
    if (!_diagnosticWork.canRestoreConsent) return;
    if (_preferences case final DiagnosticPreferenceStore preferences) {
      unawaited(
        _diagnosticWork.restoreConsent(
          () => preferences.readAutomaticDiagnostics(userId: userId),
          current: _ownsConsent(userId),
        ),
      );
    }
  }

  /// A guest renewal replaces the operation but keeps its lineage.
  bool Function() _ownsConsent(String? userId) {
    final lineage = _sessionOperation.lineage;
    return () =>
        !_disposed &&
        _currentLineage(lineage) &&
        isSignedIn &&
        profile?.userId == userId;
  }

  Future<void> _initializeDiagnostics() async {
    // Missing observations disable preparation, never application startup.
    if (_diagnostics != null) await _safe(_loadDiagnosticMetadata());
  }

  Future<void> _loadDiagnosticMetadata() async {
    final platform = _diagnosticPlatform;
    if (platform == null) return;
    final metadata = await platform.diagnosticMetadata().timeout(
      const Duration(seconds: 3),
    );
    if (!_disposed) _diagnostics?.setMetadata(metadata);
  }

  /// The installed version as the license page shows it, read from the native
  /// diagnostic metadata (versionName, versionCode): `<version> (<build>)`, the
  /// version alone, or null when it is unknown. Never throws.
  Future<String?> installedVersionLabel() async {
    final platform = _diagnosticPlatform;
    if (platform == null) return null;
    try {
      final metadata = DiagnosticMetadata.fromJson(
        await platform.diagnosticMetadata().timeout(const Duration(seconds: 2)),
      );
      final version = metadata.appVersion;
      if (version == null) return null;
      final build = metadata.appBuild;
      return build == null ? version : '$version ($build)';
    } catch (_) {
      return null;
    }
  }

  Future<void> setAutomaticDiagnostics(bool enabled) async {
    if (_disposed || _diagnostics == null) return;
    final userId = isSignedIn ? profile?.userId : null;
    if (enabled && (userId == null || !_sessionOperation.isCurrent)) {
      _diagnosticWork.unsavedConsent = true;
      notifyListeners();
      return;
    }
    await _diagnosticWork.saveConsent(
      enabled ? userId : null,
      current: _ownsConsent(userId),
    );
  }

  Future<void> _storeDiagnosticConsent(String? userId, void Function() check) {
    if (_preferences case final DiagnosticPreferenceStore preferences) {
      return _stored(
        () => preferences.writeAutomaticDiagnostics(userId),
        check: check,
      );
    }
    throw StateError('diagnostics_preference_unavailable');
  }

  void _withdrawAutomaticDiagnostics() {
    if (!_disposed && _diagnostics != null) _diagnosticWork.withdrawConsent();
  }

  Future<void> runDiagnostics({required bool sendReport}) async {
    final service = _diagnostics;
    if (_disposed || service == null || diagnosticsBusy) return;
    _syncDiagnosticSession();
    final lineage = _sessionOperation.lineage;
    final account = profile?.userId;
    await _diagnosticWork.collect(
      sendReport: sendReport,
      sameSession: () =>
          !_disposed &&
          identical(lineage, _sessionOperation.lineage) &&
          profile?.userId == account,
      prepare: (current) => _prepareDiagnosticReport(service, current),
    );
  }

  Future<DiagnosticReport?> _prepareDiagnosticReport(
    DiagnosticService service,
    bool Function() current,
  ) async {
    await _loadDiagnosticMetadata();
    if (!current()) return null;
    // A missing observation stays unknown. Never read business certificates
    // or storage merely to fill a report: such reads can purge corrupt data.
    final platform = _diagnosticPlatform;
    final observed = platform == null
        ? null
        : await _observe(platform.diagnosticSnapshot);
    if (!current()) return null;
    final sample = observed ?? tunnelState;
    var protection = observed?.systemProtection ?? const SystemVpnProtection();
    if (_tunnel case final VpnSystemProtectionGateway gateway) {
      protection = await _observe(gateway.getSystemVpnProtection) ?? protection;
    }
    if (!current()) return null;
    final protocol = sample.protocol ?? selectedProtocol;
    final now = DateTime.now();
    int? age(DateTime? at) =>
        at == null ? null : now.difference(at).inMilliseconds;
    final snapshot = <String, Object?>{
      'phase': observed == null ? 'unknown' : _diagnosticPhase(observed.phase),
      if (observed != null && observed.ipFamilies.isNotEmpty)
        'ip_families': observed.ipFamilies,
      'always_on': ?protection.alwaysOn,
      'lockdown': ?protection.lockdown,
      if (observed != null && observed.isConnected)
        'connection_duration_ms': ?age(observed.connectedAt),
      'handshake_age_ms': ?age(observed?.latestHandshake),
      'bytes_sent': ?observed?.sentBytes,
      'bytes_received': ?observed?.receivedBytes,
      'recovery_state': switch (protection.resumeState) {
        SystemProtectionResumeState.waitingNetwork => 'pending',
        SystemProtectionResumeState.restoring => 'retrying',
        SystemProtectionResumeState.blocked => 'failed',
        _ => 'unknown',
      },
      if (sessionTermination case final cleanup?)
        'cleanup_state': cleanup.isComplete
            ? 'completed'
            : cleanup.inProgress
            ? 'pending'
            : 'failed',
    };
    final checks = <Map<String, Object?>>[
      {
        'id': 'tunnel_connection',
        'result': switch (observed?.phase) {
          null => 'unknown',
          VpnRuntimePhase.connected => 'passed',
          VpnRuntimePhase.error => 'failed',
          _ => 'skipped',
        },
        if (observed?.phase == VpnRuntimePhase.error)
          'code': ?observed?.messageCode,
      },
      {'id': 'handshake', 'result': 'unknown'},
      {'id': 'certificate', 'result': 'skipped'},
      // Settings do not prove that traffic is blocked or routed correctly.
      {'id': 'kill_switch', 'result': 'unknown'},
      {'id': 'connectivity', 'result': 'skipped'},
      {'id': 'api_reachability', 'result': 'skipped'},
      {'id': 'secure_storage', 'result': 'skipped'},
    ];
    return service.prepareFull(
      snapshot: snapshot,
      checks: checks,
      state: observed == null ? 'unknown' : _diagnosticState(observed),
      protocol: protocol.apiValue,
    );
  }

  Future<T?> _observe<T>(Future<T> Function() read) async {
    try {
      return await read().timeout(const Duration(seconds: 3));
    } catch (_) {
      return null;
    }
  }

  Future<void> retryDiagnosticReport() async {
    if (_disposed || diagnosticsBusy) return;
    _syncDiagnosticSession();
    await _diagnostics?.retryManual();
  }

  Future<void> exportDiagnosticReport() async {
    final report = diagnosticReport;
    final platform = _diagnosticPlatform;
    if (_disposed || report == null || platform == null) return;
    await _diagnosticWork.exportReport(report, (json) async {
      try {
        await platform.exportDiagnosticReport(json);
      } on NativeVpnException catch (error) {
        // Another export still owns the picker: this request did not fail.
        if (error.code != 'diagnostic_export_in_progress') rethrow;
      }
    });
  }

  void clearDiagnosticReport() => _diagnosticWork.clearReport();

  void cancelDiagnosticSending() => _diagnosticWork.cancelSending();

  void _recordDiagnosticError(
    String code, {
    String domain = 'tunnel',
    VpnProtocol? protocol,
    int? httpStatus,
  }) {
    if (_disposed || _diagnostics == null) return;
    try {
      _syncDiagnosticSession();
      final stage = _diagnosticErrorStage(code, domain);
      _diagnostics.recordError(
        code,
        domain: domain,
        stage: stage,
        operation: switch (stage) {
          'disconnect' || 'cleanup' => 'disconnect',
          'recovery' => 'restore',
          'certificate_renewal' => 'renew',
          _ => domain == 'api' ? 'refresh' : 'connect',
        },
        protocol:
            (protocol ?? tunnelState.protocol ?? selectedProtocol).apiValue,
        state: 'error',
        httpStatus: httpStatus,
      );
    } catch (_) {
      /* Diagnostics cannot replace a business error. */
    }
  }

  void _recordDiagnosticState(VpnRuntimeState state) {
    if (state.phase == tunnelState.phase &&
        state.messageCode == tunnelState.messageCode) {
      return;
    }
    try {
      _syncDiagnosticSession();
      _diagnostics?.recordEvent(
        source: 'native',
        stage: _diagnosticPhase(state.phase),
        event: state.phase == VpnRuntimePhase.error ? 'error' : 'info',
        code: state.phase == VpnRuntimePhase.error ? state.messageCode : null,
      );
      if (state.phase == VpnRuntimePhase.error && state.messageCode != null) {
        _recordDiagnosticError(state.messageCode!, protocol: state.protocol);
      }
    } catch (_) {
      /* Observation must not influence state handling. */
    }
  }

  void _recordDiagnosticTiming(
    String stage,
    String event,
    int duration,
    int? status,
  ) {
    if (_disposed) return;
    _syncDiagnosticSession();
    _diagnostics?.recordEvent(
      source: 'flutter',
      stage: _diagnosticTimingStage(stage),
      event: event == 'event' ? 'info' : event,
      durationMs: duration,
      httpStatus: status,
    );
  }
}

String _diagnosticState(VpnRuntimeState state) => state.isReconnecting
    ? 'recovering'
    : switch (state.phase) {
        VpnRuntimePhase.idle => 'disconnected',
        VpnRuntimePhase.authorizing ||
        VpnRuntimePhase.preparing ||
        VpnRuntimePhase.connecting => 'connecting',
        _ => state.phase.name,
      };

String _diagnosticPhase(VpnRuntimePhase phase) => switch (phase) {
  VpnRuntimePhase.idle || VpnRuntimePhase.connected => 'completed',
  VpnRuntimePhase.authorizing => 'authentication',
  VpnRuntimePhase.preparing => 'enrollment',
  VpnRuntimePhase.connecting => 'handshake',
  VpnRuntimePhase.disconnecting => 'disconnect',
  VpnRuntimePhase.error => 'unknown',
};

String _diagnosticErrorStage(String code, String domain) {
  if (code.contains('storage')) return 'storage';
  if (code.contains('stop') || code.contains('disconnect')) return 'disconnect';
  if (code.contains('cleanup') || code.contains('clear_failed')) {
    return 'cleanup';
  }
  if (code.contains('resume') || code.contains('recovery')) return 'recovery';
  if (code.contains('renew')) return 'certificate_renewal';
  if (code.startsWith('tls_') || code.contains('handshake')) return 'handshake';
  if (code.contains('certificate')) return 'certificate';
  if (code.startsWith('tun_')) return 'adapter_create';
  if (code.contains('service')) return 'service_start';
  if (domain == 'api') return 'api_response';
  return 'tunnel_start';
}

String _diagnosticTimingStage(String stage) {
  if (stage.startsWith('storage.') ||
      stage == 'rpc.cacheWireGuardProfile' ||
      stage == 'rpc.cacheAmneziaProfile' ||
      stage == 'rpc.discardPreparedProfile' ||
      stage == 'rpc.readPreparedTarget' ||
      stage == 'rpc.hasCachedProfile') {
    return 'storage';
  }
  if (stage == 'http.open') return 'api_request';
  if (stage.startsWith('http.')) return 'api_response';
  if (stage.contains('disconnect') || stage.contains('stop')) {
    return 'disconnect';
  }
  if (stage.contains('renew')) return 'certificate_renewal';
  if (stage.contains('revoke')) return 'profile_revoke';
  if (stage.contains('csr') || stage.contains('certificate')) {
    return 'certificate';
  }
  if (stage.startsWith('prepare.')) return 'enrollment';
  if (stage.contains('handshake')) return 'handshake';
  if (stage.contains('connect')) return 'tunnel_start';
  return 'unknown';
}
