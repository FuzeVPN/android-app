part of 'app_controller.dart';

extension VpnFavorites on VpnAppController {
  Set<String> get favoriteLocationIds => _favorites.current;
  bool get favoritesSaving => _favorites.saving;
  bool get favoritesLoading => _favorites.loading;
  bool get canChangeFavorites => _favorites.canEdit;
  bool get favoritesAtLimit => _favorites.atLimit;
  bool isFavoriteLocation(String id) => favoriteLocationIds.contains(id);

  // Only the complete catalogue counts, never a search or protocol filter.
  List<String> get unavailableFavoriteIds {
    if (favoriteLocationIds.isEmpty || locations.isEmpty) return const [];
    final missing = Set.of(favoriteLocationIds)
      ..removeAll(locations.map((location) => location.id));
    return missing.toList()..sort();
  }

  Future<void> removeUnavailableFavorite(String id) async {
    // The catalogue can change while the user is choosing a saved ID.
    if (favoritesSaving ||
        locations.isEmpty ||
        locations.any((location) => location.id == id)) {
      return;
    }
    await _favorites.remove(id);
  }

  Future<void> reloadFavoriteLocations() => _favorites.load();

  /// Optimistic selection with ordered durable writes. A failed write restores
  /// the last saved state, and a late result never overwrites a newer action.
  Future<void> toggleFavoriteLocation(Location location) =>
      _favorites.toggle(location.id);
}
