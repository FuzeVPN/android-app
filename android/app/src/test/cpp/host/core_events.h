// The error events of the pinned Core, read from its real headers. They live in
// their own translation unit (openvpn_core_events_host.cpp): those headers
// cannot share one with the fake client of host/client/ovpncli.cpp.
#pragma once
#include <string>
#include <vector>

namespace core_events {
struct CoreEvent {
  std::string name;
  bool error = false;
  bool fatal = false;
  std::string info;
};
// One event per ClientEvent::Type, with Core's own name and flags, and no info.
std::vector<CoreEvent> All();
// What Core reports for a RESTART or HALT control message received from the server.
CoreEvent ForHaltRestart(const std::string& message);
}  // namespace core_events
