part of 'app_controller.dart';

extension VpnFavorites on VpnAppController {
  Set<String> get favoriteLocationIds => _favorites.current;
  bool get favoritesSaving => _favorites.saving;
  bool get favoritesLoading => _favorites.loading;
  bool get canChangeFavorites => _favorites.canEdit;
  bool isFavoriteLocation(String id) => favoriteLocationIds.contains(id);

  Future<void> reloadFavoriteLocations() => _favorites.load();

  /// Optimistic selection with ordered durable writes. A failed write restores
  /// the last saved state, and a late result never overwrites a newer action.
  Future<void> toggleFavoriteLocation(Location location) =>
      _favorites.toggle(location.id);
}
