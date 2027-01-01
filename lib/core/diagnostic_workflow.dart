import 'diagnostics.dart';
import 'session_lifecycle.dart';

/// Consent belongs to a verified account. Manual collection and export have
/// separate lifetimes, but a new collection must wait for an explicit choice.
final class DiagnosticWorkflow {
  DiagnosticWorkflow(
    this._service, {
    required this._storeConsent,
    required this._syncSession,
    required this._notify,
  });

  final DiagnosticService? _service;
  final Future<void> Function(String?, void Function()) _storeConsent;
  final void Function() _syncSession;
  final void Function() _notify;

  int _consentRevision = 0;
  bool _saving = false;
  Future<void> _writes = Future<void>.value();

  int _reportRevision = 0;
  bool _collecting = false;
  bool _sendRequested = false;
  bool _exporting = false;

  bool get busy => _collecting || _saving || (_service?.isSending ?? false);
  bool get exporting => _exporting;
  bool get canRestoreConsent => _consentRevision == 0;

  /// The failed choice, if any. A failed withdrawal leaves consent off in
  /// memory and must be retryable without first granting consent again.
  bool? unsavedConsent;
  bool preparationFailed = false;
  bool exportFailed = false;

  /// Load once at startup. Any explicit admission or toggle supersedes this
  /// read, even for the same account.
  Future<void> restoreConsent(
    Future<bool> Function() read, {
    required bool Function() current,
  }) async {
    if (!canRestoreConsent) return;
    final revision = ++_consentRevision;
    try {
      final enabled = await read().timeout(const Duration(seconds: 2));
      if (revision == _consentRevision && current()) {
        _service?.setAutomaticConsent(enabled);
      }
    } catch (_) {
      // An unavailable or unrecognized consent leaves reporting off.
    }
  }

  /// A native write cannot be cancelled by timing out. Wait for the actual
  /// result and abandon a pending retry once the choice has changed.
  Future<void> _beginConsentWrite(String? account, int revision) {
    unsavedConsent = null;
    void check() {
      if (revision != _consentRevision) {
        throw const SessionOperationCancelled();
      }
    }

    final write = _writes.then((_) {
      // A revoked opt-in still waiting for its turn should never reach
      // storage. Always attempt a withdrawal, even before a later opt-in.
      if (account != null) check();
      return _storeConsent(account, check);
    });
    _writes = write.then<void>((_) {}, onError: (Object _) {});
    // Revoke immediately, after queuing the write. A synchronous listener
    // can make another choice, and its write must come after this one.
    if (account == null) _service?.setAutomaticConsent(false);
    return write;
  }

  Future<void> saveConsent(
    String? account, {
    required bool Function() current,
  }) async {
    _saving = true;
    final revision = ++_consentRevision;
    final write = _beginConsentWrite(account, revision);
    _notify();
    try {
      await write;
      if (revision == _consentRevision && current()) {
        _service?.setAutomaticConsent(account != null);
      }
    } catch (_) {
      if (revision == _consentRevision) unsavedConsent = account != null;
    } finally {
      if (revision == _consentRevision) _saving = false;
      _notify();
    }
  }

  /// A new admission cannot inherit an opt-in. The preceding account's
  /// write may still be in progress, so use the same queue for this reset.
  void withdrawConsent() {
    _saving = false;
    _beginConsentWrite(null, ++_consentRevision).ignore();
  }

  Future<void> collect({
    required bool sendReport,
    required bool Function() sameSession,
    required Future<DiagnosticReport?> Function(bool Function()) prepare,
  }) async {
    final service = _service;
    if (service == null || busy) return;
    final revision = ++_reportRevision;
    bool current() => revision == _reportRevision && sameSession();
    _collecting = true;
    _sendRequested = sendReport;
    preparationFailed = false;
    exportFailed = false;
    _notify();
    try {
      final report = await prepare(current);
      if (report == null || !_sendRequested || !current()) return;
      _syncSession();
      if (_sendRequested && current()) await service.sendManual(report);
    } catch (_) {
      if (current()) preparationFailed = true;
    } finally {
      if (revision == _reportRevision) _collecting = false;
      _notify();
    }
  }

  /// Cancelling transmission still allows a local report to finish.
  void cancelSending() {
    _sendRequested = false;
    _service?.cancelManual();
  }

  /// Forget the collection, without releasing an open native picker.
  void clearReport() {
    _reportRevision++;
    _collecting = false;
    _sendRequested = false;
    preparationFailed = false;
    exportFailed = false;
    _service?.clearPrepared();
    _notify();
  }

  Future<void> exportReport(
    DiagnosticReport report,
    Future<void> Function(String) save,
  ) async {
    if (_exporting) return;
    final revision = _reportRevision;
    // A listener can clear the report before the picker opens. The account
    // can also change while it stays open, invalidating a late failure.
    bool current() =>
        revision == _reportRevision &&
        identical(report, _service?.preparedReport);
    _exporting = true;
    exportFailed = false;
    _notify();
    try {
      if (current()) await save(report.json);
    } catch (_) {
      if (current()) exportFailed = true;
    } finally {
      _exporting = false;
      _notify();
    }
  }
}
