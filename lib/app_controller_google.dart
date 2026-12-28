part of 'app_controller.dart';

extension _GoogleAccountOperations on VpnAppController {
  GoogleIdentitySnapshot _googleIdentity() {
    if (_session == null &&
        !_sessionOperation.isCurrent &&
        sessionTermination == null &&
        !_disposed) {
      _openSessionScope();
    }
    return GoogleIdentitySnapshot(
      userId: profile?.userId,
      accessToken: token,
      session: _identityOf(_session),
      scope: _sessionOperation,
      isGuest: profile?.isGuest == true,
      canManageAccount:
          profile?.canManageAccount == true &&
          profile?.profileRedacted == false,
    );
  }

  bool _googleIdentityMatches(GoogleIdentitySnapshot before) =>
      !_disposed &&
      identical(before.scope, _sessionOperation) &&
      _sessionOperation.isCurrent &&
      before.userId == profile?.userId &&
      identical(before.session, _identityOf(_session));

  bool _canBeginGoogle(GoogleAuthPurpose purpose) {
    if (_disposed ||
        _isAuthenticating ||
        sessionTermination != null ||
        isIdentityBusy ||
        isConnecting ||
        _guestActionOwner != null ||
        _guestRenewing ||
        _guestResuming ||
        _guestRetryDelay != null) {
      return false;
    }
    if (purpose == GoogleAuthPurpose.claim) {
      return profile?.isGuest == true && profile?.canClaimAccount == true;
    }
    // Association from the profile is a separate future screen. Authenticate
    // may deliberately replace a guest or restricted Play session after proof.
    return purpose == GoogleAuthPurpose.authenticate &&
        (_session == null ||
            profile?.isGuest == true ||
            profile?.profileRedacted == true);
  }

  void _googleChanged() {
    if (_disposed) return;
    if (_googleAuth.hasPendingIntent &&
        profile?.isGuest == true &&
        _guestActionOwner == null) {
      _googleGuestOwner = Object();
      _guestActionOwner = _googleGuestOwner;
    } else if (!_googleAuth.hasPendingIntent &&
        identical(_guestActionOwner, _googleGuestOwner)) {
      _guestActionOwner = null;
      _googleGuestOwner = null;
    }
    // A conversion deferred behind the intent runs once it has ended.
    if (!_googleAuth.hasPendingIntent) _scheduleSessionUpgrade();
    notifyListeners();
  }

  Future<bool> _admitGoogleSession(
    GoogleAuthenticatedResult result,
    GoogleIdentitySnapshot before,
    bool Function() isCurrent,
  ) async {
    if (!_googleIdentityMatches(before) || !isCurrent()) return false;
    try {
      return await _adoptGoogleSession(result, before, isCurrent);
    } finally {
      // The cancellation of an intent ends its session by itself.
      if (isCurrent()) _logoutUnlessAdopted(result.session);
    }
  }

  Future<bool> _adoptGoogleSession(
    GoogleAuthenticatedResult result,
    GoogleIdentitySnapshot before,
    bool Function() isCurrent,
  ) async {
    // The server owns the expiry of the session it just delivered; /me below
    // proves it valid even if the device clock runs ahead.
    final candidate = result.session;
    final verified = await _readGoogleProfile(
      candidate.accessToken,
      () => _googleIdentityMatches(before) && isCurrent(),
    );
    if (verified == null) return false;
    if (verified.isGuest ||
        verified.profileRedacted ||
        !verified.canManageAccount ||
        verified.authMethods?.contains('google') != true) {
      throw const ApiProtocolException();
    }
    if (_session != null) {
      // Only the explicit login screen reaches here; the guest is kept until
      // the candidate is proven. No subscription, device or key is transferred.
      // This voluntary end revokes the automatic guest resume with the session
      // it erases: until then, going back leaves the guest as it was.
      final oldToken = token;
      // Written by native code before the end erases the session, as in
      // _signOut.
      final Future<bool>? nativeLogout = _beginNativeLogout();
      await _terminateSession();
      if (oldToken != null) {
        unawaited(_logoutRemotely(oldToken, nativeLogout: nativeLogout));
      }
      if (_disposed || sessionTermination != null || !isCurrent()) return false;
    }
    _sessionOperation.invalidate();
    _openSessionScope();
    final operation = _sessionOperation;
    operation.check();
    if (!isCurrent()) return false;
    try {
      final restored = await _setSession(
        candidate,
        verificationNeeded: verified.emailVerified == false,
        authorizationCurrent: isCurrent,
      );
      // The candidate, whatever renewal of its access token is current.
      final bool candidateKept = identical(
        _identityOf(_session),
        _identityOf(candidate),
      );
      if (!isCurrent()) {
        if (candidateKept && operation.isCurrent) {
          await _terminateSession();
        }
        return false;
      }
      if (restored &&
          result.verificationEmailSent == false &&
          verified.emailVerified == false) {
        notice = _controllerNotice('account_created_email_unavailable');
      }
      // Profile/catalog restoration may need a retry after the candidate was
      // already verified and durably committed. That is an admitted session,
      // not a still-pending Google intent to revoke on Back.
      return restored || (candidateKept && hasPendingAccountRestoration);
    } on NativeVpnException catch (error) {
      if (operation.isCurrent) await _handleInitialSessionWriteFailure(error);
      return false;
    } on SessionOperationCancelled {
      if (operation.isCurrent && !isCurrent()) {
        await _terminateSession();
      }
      return false;
    }
  }

  /// The account that [access] opens. Null once the intent it proves is over.
  Future<UserProfile?> _readGoogleProfile(
    String access,
    bool Function() current,
  ) async {
    try {
      final read = await _readProfile(
        access,
        check: () {
          if (!current()) throw const SessionOperationCancelled();
        },
      );
      return current() ? read : null;
    } on SessionOperationCancelled {
      return null;
    }
  }

  /// The pending intent, which holds every other guest action back, hands its
  /// own guest over to the renewal. A guest that cannot be renewed keeps its
  /// session and its tunnel here: the intent stays cancellable, and the next
  /// ordinary request ends that session.
  Future<bool> _renewGoogleGuest(GoogleIdentitySnapshot before) async {
    final owner = _googleGuestOwner;
    if (!_googleIdentityMatches(before) ||
        profile?.isGuest != true ||
        owner == null ||
        !identical(_guestActionOwner, owner)) {
      return false;
    }
    return await _renewGuestSession(owner: owner) == _GuestRecovery.admitted &&
        !_disposed &&
        profile?.userId == before.userId;
  }

  Future<bool> _admitGoogleClaim(
    GoogleIdentitySnapshot before,
    bool Function() isCurrent,
  ) async {
    if (!_googleIdentityMatches(before) ||
        !isCurrent() ||
        before.userId == null ||
        before.accessToken == null) {
      return false;
    }
    bool current() => _googleIdentityMatches(before) && isCurrent();
    final next = await _readGoogleProfile(before.accessToken!, current);
    if (next == null) return false;
    if (next.userId != before.userId) throw const ApiProtocolException();
    if (next.isGuest ||
        next.profileRedacted ||
        !next.canManageAccount ||
        next.authMethods?.contains('google') != true) {
      return false;
    }
    // Only the initiating session receives personal permissions. Conversion
    // changes profile metadata, never the bearer, logical device or live VPN.
    profile = next;
    mayNeedEmailVerification = next.emailVerified == false;
    final store = _guestStore;
    if (store != null) {
      await _safe<void>(
        _stored(
          store.clearGuestCredentials,
          check: () {
            if (!current()) throw const SessionOperationCancelled();
          },
        ),
      );
    }
    if (!isCurrent() || !_googleIdentityMatches(before)) return false;
    if (_googleAuth.claimEmailUnsent && mayNeedEmailVerification) {
      notice = _controllerNotice('account_created_email_unavailable');
    }
    _guestMessage = 'guest.claimSuccess';
    return true;
  }
}
