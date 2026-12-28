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

  /// Null for a choice never made, lost for good, or not readable for now;
  /// only the last one is read again.
  Future<String?> _readUiPreference(String key) async {
    try {
      return await _uiPreference(key);
    } on NativeVpnException catch (error) {
      if (_isTransientNativeFailure(error)) _unreadUiPreferences.add(key);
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
    await Future.wait([
      for (final key in _unreadUiPreferences.toList())
        () async {
          String? value;
          try {
            value = await _uiPreference(
              key,
            ).timeout(const Duration(seconds: 5));
          } on TimeoutException {
            return;
          } on NativeVpnException catch (error) {
            if (_isTransientNativeFailure(error)) return;
          } catch (_) {}
          final choice = key == 'protocol' || key == 'location';
          // A connection already under way goes where it was asked to. The
          // follow of a move connects nothing, and keeps its own target.
          if (_disposed ||
              choice &&
                  (isChangingLocation ||
                      !identical(owner, _connectionOwner) &&
                          !identical(_migrationFollowOwner, _connectionOwner) &&
                          _connectionOwner != null)) {
            return;
          }
          // Read or made anew meanwhile: that one is newer.
          if (!_unreadUiPreferences.remove(key)) return;
          await _applyUiPreference(key, value);
          applied = true;
          choices |= choice;
        }(),
    ]);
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
        _preferredLocationId = value;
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
        selectedLocation = chosen;
        _locationSelectionGeneration++;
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
    if (_unreadUiPreferences.remove(key) && !_choicesUnread) {
      _withdrawNotice(_unreadChoicesNotice);
    }
    if (notice?.messageKey == 'notice.preferenceSave.message' &&
        notice?.arguments['preference'] == key) {
      notice = null;
    }
    notifyListeners();
    final AppNotice? failure = _connectionNotice;
    final write = _uiPreferenceWrites.then((_) async {
      try {
        // A newer choice is written next: this one gives way to it.
        await _stored(
          persist,
          check: () {
            if (epoch != _uiPreferenceEpochs[key]) {
              throw const SessionOperationCancelled();
            }
          },
        );
        if (epoch == _uiPreferenceEpochs[key]) {
          _unsavedUiPreferences.remove(key);
        }
      } catch (_) {
        if (!_disposed && epoch == _uiPreferenceEpochs[key]) {
          _unsavedUiPreferences.add(key);
          // Told late, it does not hide why a connection asked since failed.
          if (connectionFailure == null ||
              identical(_connectionNotice, failure)) {
            notice = AppNotice(
              titleKey: 'notice.preferenceSave.title',
              messageKey: 'notice.preferenceSave.message',
              arguments: {'preference': key},
            );
          }
        }
      } finally {
        if (!_disposed && epoch == _uiPreferenceEpochs[key]) notifyListeners();
      }
    });
    _uiPreferenceWrites = write;
    await write;
  }
}
