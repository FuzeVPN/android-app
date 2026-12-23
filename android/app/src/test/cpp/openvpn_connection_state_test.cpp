#include "../../main/cpp/openvpn_connection_state.h"
#include <cassert>
#include <iostream>

using fuzevpn::openvpn::ConnectionState;

constexpr int LifecycleCases() {
  int cases = 0;
  for (const auto* interruption : {"RECONNECTING", "PAUSE", "TUN_TEARDOWN"}) {
    ConnectionState state;
    assert(state.Event("CONNECTED", false, "")->state == "connected");
    assert(state.connected());
    assert(state.Event(interruption, false, "")->reason == "openvpn_reconnect_required");
    assert(!state.connected());
    assert(!state.Event("CONNECTED", false, ""));
    state.RequestStop();
    assert(state.Complete(false).reason == "openvpn_reconnect_required");
    assert(!state.connected());
    ConnectionState replacement;
    assert(!replacement.connected());
    replacement.Event("CONNECTED", false, "");
    assert(replacement.connected());
    ++cases;
  }
  {
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    assert(state.Complete(false).reason == "tunnel_disconnected");
    assert(!state.connected());
    assert(!state.Event("CONNECTED", false, ""));
    ++cases;
  }
  {
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    assert(state.Event("DISCONNECTED", false, "")->reason == "tunnel_disconnected");
    assert(!state.connected());
    assert(state.Complete(false).state == "error");
    ++cases;
  }
  for (const auto* failure : {"tls_certificate_revoked", "tls_handshake_failed", "tun_permission_revoked"}) {
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    state.Event("RECONNECTING", false, "");
    assert(state.Event("FATAL", true, failure)->reason == failure);
    assert(!state.connected());
    assert(state.Event("TUN_TEARDOWN", false, "") == std::nullopt);
    assert(state.Event("RECONNECTING", false, "")->reason == failure);
    state.RequestStop();
    assert(state.Complete(true).reason == failure);
    ++cases;
  }
  {
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    state.Event("TUN_TEARDOWN", false, "");
    state.RequestStop();
    assert(state.Event("FATAL", true, "tls_certificate_revoked")->reason == "tls_certificate_revoked");
    assert(state.Complete(true).reason == "tls_certificate_revoked");
    assert(!state.connected());
    ++cases;
  }
  {
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    state.RequestStop();
    assert(!state.connected());
    assert(!state.Event("DISCONNECTED", false, ""));
    assert(state.Complete(false).state == "idle");
    ++cases;
  }
  {
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    assert(state.Event("TRANSPORT_ERROR", true, "transport_failed")->reason == "openvpn_reconnect_required");
    assert(!state.connected());
    ++cases;
  }
  return cases;
}

// Orders of cause, stop request and completion that the cases above do not
// reach. Counted apart so that the 11 lifecycle cases stay as they are.
constexpr int CauseAndStopCases() {
  int cases = 0;
  {
    // Without a cause or a stop request, the worker's own status decides.
    ConnectionState state;
    assert(state.Complete(true).reason == "openvpn_core_status_error");
    assert(!state.Event("CONNECTED", false, ""));
    assert(!state.connected());
    ++cases;
  }
  {
    // A stop request outlives completion: nothing is recorded afterwards and
    // a repeated report stays idle.
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    state.RequestStop();
    assert(!state.Event("FATAL", true, "tls_handshake_failed"));
    assert(state.Complete(true).state == "idle");
    assert(!state.Event("RECONNECTING", false, ""));
    assert(!state.Event("CONNECTED", false, ""));
    assert(state.Complete(false).state == "idle");
    assert(!state.connected());
    ++cases;
  }
  {
    // The first definitive cause is kept, before and during a stop.
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    assert(state.Event("FATAL", true, "profile_rejected")->reason == "profile_rejected");
    assert(state.Event("FATAL", true, "tls_handshake_failed")->reason == "profile_rejected");
    state.RequestStop();
    assert(!state.Event("FATAL", true, "tls_handshake_failed"));
    assert(state.Complete(false).reason == "profile_rejected");
    assert(state.Complete(true).reason == "profile_rejected");
    ++cases;
  }
  {
    // DISCONNECTED after a recoverable interruption leaves it recoverable: a
    // security failure racing the stop still replaces it.
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    state.Event("PAUSE", false, "");
    assert(state.Event("DISCONNECTED", false, "")->reason == "openvpn_reconnect_required");
    state.RequestStop();
    assert(state.Event("FATAL", true, "openvpn_auth_failed")->reason == "openvpn_auth_failed");
    assert(state.Complete(false).reason == "openvpn_auth_failed");
    ++cases;
  }
  {
    // Alone, DISCONNECTED records a definitive cause: no later event replaces it.
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    state.Event("DISCONNECTED", false, "");
    assert(state.Event("RECONNECTING", false, "")->reason == "tunnel_disconnected");
    assert(state.Event("FATAL", true, "tls_handshake_failed")->reason == "tunnel_disconnected");
    state.RequestStop();
    assert(!state.Event("FATAL", true, "tls_handshake_failed"));
    assert(state.Complete(true).reason == "tunnel_disconnected");
    ++cases;
  }
  return cases;
}

// A Core worker that stops ticking while connected (blocked in a synchronous
// send) is a recoverable interruption, reported once: never before the
// connection proof, never after a stop request.
constexpr int StallCases() {
  int cases = 0;
  {
    ConnectionState state;
    assert(!state.Stalled());  // Connecting: Android bounds the handshake wait itself.
    state.Event("CONNECTED", false, "");
    const auto update = state.Stalled();
    assert(update && update->state == "error" && update->reason == "openvpn_reconnect_required");
    assert(!state.connected());
    assert(!state.Stalled());
    assert(!state.Event("CONNECTED", false, ""));
    state.RequestStop();
    assert(state.Complete(false).reason == "openvpn_reconnect_required");
    ++cases;
  }
  {
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    state.RequestStop();
    assert(!state.Stalled());  // The user's stop is not an interruption.
    assert(state.Complete(false).reason == "disconnected");
    ++cases;
  }
  {
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    assert(state.Stalled());
    state.RequestStop();
    // A later definitive failure still outranks the recoverable stall.
    assert(state.Event("TLS_ALERT_BAD_CERTIFICATE", true, "tls_alert_bad_certificate")->reason ==
           "tls_alert_bad_certificate");
    assert(state.Complete(false).reason == "tls_alert_bad_certificate");
    ++cases;
  }
  return cases;
}

// A restart the server announced (its clean stop) and an interruption before the
// first proof: both are recoverable, as a server that vanishes is. Only a
// refused pushed option, which keeps a code of its own, is definitive.
constexpr int RestartCases() {
  int cases = 0;
  {
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    assert(state.Event("CLIENT_RESTART", true, "openvpn_reconnect_required")->reason ==
           "openvpn_reconnect_required");
    assert(!state.connected());
    assert(state.Event("TUN_TEARDOWN", false, "") == std::nullopt);
    state.RequestStop();
    // Still recoverable: a security failure racing the stop replaces it.
    assert(state.Event("FATAL", true, "tls_certificate_revoked")->reason == "tls_certificate_revoked");
    assert(state.Complete(false).reason == "tls_certificate_revoked");
    ++cases;
  }
  {
    ConnectionState state;
    assert(state.Event("CLIENT_RESTART", true, "openvpn_client_restart")->reason ==
           "openvpn_client_restart");
    // Core reconnects by itself 5 s later: the refusal stays the cause.
    assert(state.Event("RECONNECTING", false, "")->reason == "openvpn_client_restart");
    state.RequestStop();
    assert(state.Complete(false).reason == "openvpn_client_restart");
    ++cases;
  }
  {
    // A silent server: Core gives up on it before any CONNECTED.
    ConnectionState state;
    const auto update = state.Event("RECONNECTING", false, "");
    assert(update && update->state == "error" && update->reason == "openvpn_reconnect_required");
    assert(!state.connected());
    assert(!state.Event("CONNECTED", false, ""));
    state.RequestStop();
    assert(state.Complete(false).reason == "openvpn_reconnect_required");
    ++cases;
  }
  return cases;
}

// Android sees the network go before Core does: the stop it then requests names
// that interruption, and is judged like the stop after one Core reported.
constexpr int InterruptedStopCases() {
  int cases = 0;
  for (const auto* failure : {"tls_certificate_revoked", "certificate_validation_failed",
                              "openvpn_auth_failed", "tun_permission_revoked"}) {
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    state.RequestStop(true);
    assert(!state.connected());
    assert(state.Event("FATAL", true, failure)->reason == failure);
    assert(state.Complete(true).reason == failure);
    ++cases;
  }
  {
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    state.RequestStop(true);
    // Shutdown noise replaces nothing.
    assert(!state.Event("CLIENT_HALT", true, "openvpn_client_halted"));
    assert(!state.Event("DISCONNECTED", false, ""));
    assert(state.Complete(false).reason == "openvpn_reconnect_required");
    ++cases;
  }
  {
    // A cause Core reported itself, definitive here, is never replaced.
    ConnectionState state;
    state.Event("CONNECTED", false, "");
    state.Event("FATAL", true, "tls_certificate_revoked");
    state.RequestStop(true);
    assert(!state.Event("FATAL", true, "openvpn_auth_failed"));
    assert(state.Complete(false).reason == "tls_certificate_revoked");
    ++cases;
  }
  return cases;
}

// These assertions exercise the production state machine during compilation
// on every Android ABI, even when no phone is attached. NDEBUG must stay off.
static_assert(LifecycleCases() == 11);
static_assert(CauseAndStopCases() == 5);
static_assert(StallCases() == 3);
static_assert(RestartCases() == 3);
static_assert(InterruptedStopCases() == 6);

int main() {
  std::cout << LifecycleCases() << " native connection lifecycle cases passed\n";
  std::cout << StallCases() << " native worker stall cases passed\n";
  std::cout << RestartCases() << " native restart cases passed\n";
  std::cout << InterruptedStopCases() << " native interrupted stop cases passed\n";
}
