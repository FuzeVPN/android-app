import 'models.dart';
import 'session_lifecycle.dart';

/// The account may still be restoring after its device read finishes.
/// Only a later request, an invalidation or a session change retires the result.
final class ListRead {
  ListRead._(this._session);

  final SessionOperation? _session;
  bool _superseded = false;
  bool _loading = true;

  bool get current => !_superseded && (_session?.isCurrent ?? true);

  void check() {
    if (!current) throw const SessionOperationCancelled();
  }

  /// Only the owner may release the spinner and notify listeners.
  bool finish() {
    if (!current) return false;
    _loading = false;
    return true;
  }
}

/// One published list. An earlier caller can still use its own reply for a
/// connection, but cannot publish over a newer request or clear its loading flag.
base class PublishedList<T, Notice extends Object> {
  PublishedList(this.value);

  T value;
  ListRead? _latest;
  Notice? _failure;

  bool get loading => _latest?._loading ?? false;

  // Startup can signal activity before it owns publication. Changing the
  // presentation flag never supersedes a request or grants it ownership.
  set loading(bool value) {
    if (value != loading) (_latest ??= ListRead._(null))._loading = value;
  }

  ListRead begin([SessionOperation? session]) {
    _latest?._superseded = true;
    return _latest = ListRead._(session);
  }

  void invalidate() {
    _latest?._superseded = true;
    _latest = null;
  }

  /// The next successful refresh withdraws only this list's own failure.
  void failed(Notice? notice) => _failure = notice;

  Notice? takeFailure() {
    final notice = _failure;
    _failure = null;
    return notice;
  }
}

/// At startup the request predates account restoration and owns publication
/// only afterwards. Preserve the choices and refusals seen at request time.
typedef CatalogueSnapshot = ({int selection, int capacity});

final class LocationCatalogue<Notice extends Object>
    extends PublishedList<List<Location>, Notice> {
  LocationCatalogue() : super(const <Location>[]);

  Location? selected;
  // A saved destination survives an empty catalogue or a temporary substitute.
  String? preferredId;
  int _selection = 0;
  int _capacity = 0;
  final _rejected = <String, int>{};

  bool get loaded => value.isNotEmpty;

  CatalogueSnapshot get snapshot =>
      (selection: _selection, capacity: _capacity);

  /// Explicit choices supersede any older suggestion, even for the same ID.
  void choose(Location location) {
    selected = location;
    preferredId = location.id;
    _selection++;
  }

  bool rejected(String id) => _rejected.containsKey(id);

  CatalogueSnapshot reject(String id) {
    _rejected[id] = ++_capacity;
    value = List.unmodifiable(value.where((item) => item.id != id));
    return snapshot;
  }

  /// The recovery request and any older answers must keep a full location
  /// hidden. A later successful catalogue may admit it again.
  void publish(
    List<Location> received,
    CatalogueSnapshot atRequest, {
    String? rejectedLocationId,
  }) {
    _rejected.removeWhere(
      (id, generation) =>
          generation <= atRequest.capacity && id != rejectedLocationId,
    );
    value = List.unmodifiable(received.where((item) => !rejected(item.id)));
  }

  /// A substitute must yield to the saved choice as soon as it is offered
  /// again. A connection in progress or a newer user choice keeps its target
  /// even when the new catalogue omits it.
  void selectFromCatalogue(
    CatalogueSnapshot atRequest, {
    required String? savedLocation,
    required bool keepSelection,
    required bool tunnelActive,
    required Location? Function(String?) tiedLocation,
  }) {
    final changed = atRequest.selection != _selection;
    final restored =
        !keepSelection &&
        !tunnelActive &&
        value.any((item) => item.id == preferredId);
    final id = changed
        ? selected?.id
        : savedLocation ??
              (restored ? preferredId : null) ??
              selected?.id ??
              preferredId;
    final offered = value.where((item) => item.id == id).firstOrNull;
    if (offered != null) {
      selected = offered;
    } else if (!changed && !keepSelection) {
      selected = loaded ? tiedLocation(id) ?? value.first : null;
    }
  }

  @override
  void invalidate() {
    super.invalidate();
    _rejected.clear();
  }
}
