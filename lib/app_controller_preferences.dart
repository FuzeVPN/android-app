part of 'app_controller.dart';

extension _UiPreferences on VpnAppController {
  Future<String?> _uiPreference(String key) => switch (key) {
    'theme' => _preferences.readThemeMode(),
    'locale' => _preferences.readLocale(),
    'protocol' => _preferences.readSelectedProtocol(),
    _ => _preferences.readSelectedLocation(),
  };

  ThemeMode _themeModeFrom(String? value) => switch (value) {
    'light' => ThemeMode.light,
    'dark' => ThemeMode.dark,
    _ => ThemeMode.system,
  };

  Future<String?> _restoreStartupPreferences(SessionOperation operation) async {
    // A foreground resume may retry unread choices. Publish a pair's
    // failures with its values, never while the other read is pending.
    final unread = <String>{};
    final (savedTheme, savedLocale) = await (
      _readUiPreference('theme', unread),
      _readUiPreference('locale', unread),
    ).wait;
    operation.check();
    _unreadUiPreferences.addAll(unread);
    themeMode = _themeModeFrom(savedTheme);
    locale = _supportedLocale(savedLocale);
    // The startup page lasts as long as the API stays silent: nothing else
    // may tell it these choices before the end.
    notifyListeners();
    // Not read, the language of the notifications stays the last one known.
    if (!_unreadUiPreferences.contains('locale')) {
      await _syncNotificationLocale();
      operation.check();
    }
    unread.clear();
    final (savedProtocol, savedLocation) = await (
      _readUiPreference('protocol', unread),
      _readUiPreference('location', unread),
    ).wait;
    operation.check();
    _unreadUiPreferences.addAll(unread);
    protocolPreference = ProtocolPreference.fromStorage(savedProtocol);
    _catalogue.preferredId = savedLocation;
    return savedLocation;
  }

  /// Null for a choice never made, lost for good, or not readable for now;
  /// only the last one is read again.
  Future<String?> _readUiPreference(String key, Set<String> unread) async {
    try {
      return await _uiPreference(key);
    } on NativeVpnException catch (error) {
      if (_isTransientNativeFailure(error)) unread.add(key);
    } catch (_) {
      // Malformed: as if it had never been made.
    }
    return null;
  }

  /// The tunnel depends on them.
  bool get _choicesUnread =>
      _unreadUiPreferences.contains('protocol') ||
      _unreadUiPreferences.contains('location');

  bool _uiPreferenceUnsaved(String key) =>
      _unsavedUiPreferences.contains(key) || _unreadUiPreferences.contains(key);

  /// Reads again what storage refused, at each occasion where it may have
  /// recovered: the end of the startup, a retry, a return to the app, and
  /// before a connection, whose work [owner] is. Bounded: a silent storage
  /// holds none of them.
  Future<void> _rereadUiPreferences({Object? owner}) async {
    var applied = false;
    var choices = false;
    Future<void> reread(String key) async {
      String? value;
      try {
        value = await _uiPreference(key).timeout(const Duration(seconds: 5));
      } on TimeoutException {
        return;
      } on NativeVpnException catch (error) {
        if (_isTransientNativeFailure(error)) return;
      } catch (_) {
        // A malformed choice has the same default as at startup.
      }
      if (_disposed) return;
      final choice = key == 'protocol' || key == 'location';
      // Only a connection that would use these choices can block a refresh.
      // Following a migration keeps its own target.
      final active = _work.owner;
      final ownsRead = owner != null && identical(owner, active);
      if (choice &&
          !ownsRead &&
          (isChangingLocation || active?.followsMigration == false)) {
        return;
      }
      // A newer read or explicit choice has already removed the key.
      if (!_unreadUiPreferences.remove(key)) return;
      await _applyUiPreference(key, value);
      applied = true;
      choices |= choice;
    }

    await Future.wait(_unreadUiPreferences.toList().map(reread));
    if (_disposed || !applied) return;
    if (!_choicesUnread) _withdrawNotice(_unreadChoicesNotice);
    if (choices) await _renewOfflineStart();
    notifyListeners();
  }

  Future<void> _applyUiPreference(String key, String? value) async {
    switch (key) {
      case 'theme':
        themeMode = _themeModeFrom(value);
      case 'locale':
        locale = _supportedLocale(value);
        await _syncNotificationLocale();
      case 'protocol':
        protocolPreference = ProtocolPreference.fromStorage(value);
      default:
        _catalogue.preferredId = value;
        // A move under way keeps its target selected until it ends.
        if (isLocationMigrationLocked &&
            locationMigration?.targetLocationId != value) {
          return;
        }
        final chosen =
            locations.where((item) => item.id == value).firstOrNull ??
            _amneziaTiedLocation(value);
        if (chosen == null || chosen.id == selectedLocation?.id) return;
        _cancelProfilePreparation();
        _catalogue.choose(chosen);
        _stealth?.unavailableDevices.clear();
        _prepareProfilesInBackground();
    }
  }

  /// The app then shows a protocol or a location nobody chose: said once, and
  /// [again] at each connection made with them.
  void _noticeUnreadChoices({bool again = false}) {
    if (!_choicesUnread ||
        !isSignedIn ||
        notice != null ||
        (_unreadChoicesNotice != null && !again)) {
      return;
    }
    notice = _unreadChoicesNotice = const AppNotice(
      titleKey: 'notice.choicesUnread.title',
      messageKey: 'notice.choicesUnread.message',
    );
  }

  /// The notice a newer cause waits behind. That of the unread choices, set
  /// again at each connection, yields to any: it would hide why a tunnel fell.
  AppNotice? get _heldNotice =>
      identical(notice, _unreadChoicesNotice) ? null : notice;

  /// Apply the in-memory choice immediately and serialize durable writes.
  /// A storage error must not trap navigation or throw from a UI callback.
  Future<void> _persistUiPreference(
    String key,
    Future<void> Function() persist,
  ) async {
    final epoch = (_uiPreferenceEpochs[key] ?? 0) + 1;
    _uiPreferenceEpochs[key] = epoch;
    bool current() => epoch == _uiPreferenceEpochs[key];
    void check() {
      if (!current()) throw const SessionOperationCancelled();
    }

    if (_unreadUiPreferences.remove(key) && !_choicesUnread) {
      _withdrawNotice(_unreadChoicesNotice);
    }
    if (notice?.messageKey == 'notice.preferenceSave.message' &&
        notice?.arguments['preference'] == key) {
      notice = null;
    }
    final AppNotice? failure = _connectionNotice;
    final write = _uiPreferenceWrites.then((_) async {
      try {
        // A newer choice is written next: this one gives way to it.
        await _stored(persist, check: check);
        if (current()) _unsavedUiPreferences.remove(key);
      } catch (_) {
        if (_disposed || !current()) return;
        _unsavedUiPreferences.add(key);
        // A late save error must not hide a newer connection failure.
        if (connectionFailure != null &&
            !identical(_connectionNotice, failure)) {
          return;
        }
        notice = AppNotice(
          titleKey: 'notice.preferenceSave.title',
          messageKey: 'notice.preferenceSave.message',
          arguments: {'preference': key},
        );
      } finally {
        if (!_disposed && current()) notifyListeners();
      }
    });
    // A listener can make the next choice synchronously.
    _uiPreferenceWrites = write;
    notifyListeners();
    await write;
  }
}
