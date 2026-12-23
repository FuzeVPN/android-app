#include "host/core_events.h"
#include <openvpn/common/arraysize.hpp>  // clievent.hpp uses it without including it
#include <openvpn/client/clievent.hpp>
#include <openvpn/client/clihalt.hpp>

namespace core_events {
namespace {
// As ovpncli.cpp fills ClientAPI::Event from a ClientEvent.
CoreEvent From(const openvpn::ClientEvent::Base& event) {
  return {event.name(), event.is_error(), event.is_fatal(), event.render()};
}
}  // namespace

std::vector<CoreEvent> All() {
  std::vector<CoreEvent> events;
  for (int type = 0; type < openvpn::ClientEvent::N_TYPES; ++type) {
    events.push_back(From(openvpn::ClientEvent::Base(static_cast<openvpn::ClientEvent::Type>(type))));
  }
  return events;
}

CoreEvent ForHaltRestart(const std::string& message) {
  const openvpn::ClientHalt parsed(message, true);
  if (parsed.restart()) return From(openvpn::ClientEvent::ClientRestart(parsed.reason()));
  return From(openvpn::ClientEvent::ClientHalt(parsed.reason()));
}
}  // namespace core_events
