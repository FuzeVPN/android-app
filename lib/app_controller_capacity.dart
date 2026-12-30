part of 'app_controller.dart';

extension _LocationCapacityRecovery on VpnAppController {
  Future<void> _refreshAfterCapacityFailure(
    ApiFailure failure,
    String locationId, {
    required void Function() check,
  }) async {
    if (!((failure.statusCode == 409 && failure.code == 'server_full') ||
        (failure.statusCode == 503 &&
            failure.code == 'capacity_unavailable'))) {
      return;
    }
    check();
    final read = _catalogue.begin(_sessionOperation);
    final snapshot = _catalogue.reject(locationId);
    notifyListeners();
    try {
      final received = await _readLocations(check: check);
      check();
      if (read.current) {
        _catalogue.publish(received, snapshot, rejectedLocationId: locationId);
      }
    } on SessionOperationCancelled {
      rethrow;
    } catch (_) {
      check();
      // Keep both the original capacity notice and the local exclusion when
      // this recovery fails. No connection is retried.
    } finally {
      if (read.finish()) notifyListeners();
    }
    check();
    // Keep the requested location. The catalogue lists alternatives,
    // but only the user can choose another node after a refusal.
    notifyListeners();
  }
}
