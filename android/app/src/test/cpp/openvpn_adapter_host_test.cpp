#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdlib>
#include <future>
#include <iostream>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>
#include "../../main/cpp/openvpn_core_adapter.cpp"
#include "host/core_events.h"

// Active in every build, unlike assert(): a failed check names its line and
// ends the process at once with exit code 1, from any thread, so a worker it
// leaves blocked cannot hold the run.
[[noreturn]] static void FailCheck(const char* file, int line, const char* condition) {
  std::cerr << file << ':' << line << ": CHECK failed: " << condition << std::endl;
  std::_Exit(1);
}
#define CHECK(condition) ((condition) ? void(0) : FailCheck(__FILE__, __LINE__, #condition))

// Offline stand-ins for the descriptor calls: numbers only, observed by the
// fixture. A duplicate is the protected number plus 1000.
namespace fuzevpn::openvpn::socket_ops {
int Duplicate(int fd) noexcept {
  std::lock_guard<std::mutex> lock(native_fixture::mutex);
  if (fd == native_fixture::fail_duplicate_for) return -1;
  ++native_fixture::duplicates_open;
  return fd + 1000;
}
void Shutdown(int fd) noexcept {
  std::lock_guard<std::mutex> lock(native_fixture::mutex);
  if (fd == native_fixture::protected_socket + 1000) native_fixture::transport_shutdown = true;
  native_fixture::changed.notify_all();
}
void Close(int) noexcept {
  std::lock_guard<std::mutex> lock(native_fixture::mutex);
  --native_fixture::duplicates_open;
}
}  // namespace fuzevpn::openvpn::socket_ops

using namespace fuzevpn::openvpn;
using namespace std::chrono_literals;
namespace {
// Records every reported state as "state/reason".
class Recorder final : public PlatformCallbacks {
 public:
  void OnCoreState(std::string_view state, std::string_view reason) override {
    std::lock_guard<std::mutex> lock(mutex_);
    states_.push_back(std::string(state) + "/" + std::string(reason));
    changed_.notify_all();
  }
  bool WaitFor(const std::string& entry, std::chrono::milliseconds timeout) {
    std::unique_lock<std::mutex> lock(mutex_);
    return changed_.wait_for(lock, timeout, [&] { return Has(entry); });
  }
  bool Seen(const std::string& entry) {
    std::lock_guard<std::mutex> lock(mutex_);
    return Has(entry);
  }
  std::string Last() {
    std::lock_guard<std::mutex> lock(mutex_);
    return states_.empty() ? "" : states_.back();
  }
  int EstablishTun(const TunPlan&) override { return -1; }
  bool ProtectSocket(int) override { return true; }
  std::optional<std::string> PkiCertificate(std::string_view) override { return std::nullopt; }
  std::optional<std::string> PkiSign(std::string_view, std::string_view, std::string_view,
                                    std::string_view, std::string_view) override { return std::nullopt; }

 private:
  bool Has(const std::string& entry) const {
    return std::find(states_.begin(), states_.end(), entry) != states_.end();
  }
  std::mutex mutex_;
  std::condition_variable changed_;
  std::vector<std::string> states_;
};
class Callbacks final : public PlatformCallbacks {
 public:
  std::atomic<bool> throw_state{false};
  int tun_calls = 0;
  void OnCoreState(std::string_view, std::string_view) override {
    if (throw_state) throw std::runtime_error("injected state allocation failure");
  }
  int EstablishTun(const TunPlan&) override { ++tun_calls; return -1; }
  bool ProtectSocket(int) override { return true; }
  std::optional<std::string> PkiCertificate(std::string_view) override { return std::nullopt; }
  std::optional<std::string> PkiSign(std::string_view, std::string_view, std::string_view,
                                    std::string_view, std::string_view) override { return std::nullopt; }
};
ValidatedProfile Profile() {
  ValidatedProfile p;
  p.content = "offline synthetic profile";
  p.data_ciphers = {"AES-256-GCM"};
  return p;
}
// The state a connected client reports for one event of the real Core, through
// the original FailureForEvent and state machine.
std::string Reported(const core_events::CoreEvent& event) {
  Recorder recorder;
  ::openvpn::Stop stop;
  AndroidCoreClient client(&recorder, {}, &stop);
  client.event({"CONNECTED"});
  client.event({event.name, event.error, event.fatal, event.info});
  return recorder.Last();
}
::openvpn::DnsOptions Dns() {
  ::openvpn::DnsOptions options;
  options.servers[0].addresses.push_back({"192.0.2.53", 0});
  return options;
}
}
int main() {
  int cases = 0;
  Callbacks callbacks;
  // The actual adapter requests stop while the fake Core is held before scope
  // registration. Actual pinned Stop::Scope must replay that early request.
  {
    native_fixture::Reset(true);
    OpenVpn3CoreSession session;
    CHECK(session.Start(Profile(), "offline.alias", &callbacks));
    {
      std::unique_lock<std::mutex> lock(native_fixture::mutex);
      CHECK(native_fixture::changed.wait_for(lock, 2s, [] { return native_fixture::setup_entered; }));
    }
    auto stopped = std::async(std::launch::async, [&] { session.Stop(false); });
    {
      std::unique_lock<std::mutex> lock(native_fixture::mutex);
      CHECK(native_fixture::changed.wait_for(lock, 2s, [] { return native_fixture::stop_requested; }));
      CHECK(stopped.wait_for(0ms) == std::future_status::timeout);
      native_fixture::release_setup = true;
      native_fixture::changed.notify_all();
    }
    CHECK(stopped.wait_for(2s) == std::future_status::ready);
    stopped.get();
    CHECK(native_fixture::stop_observed && native_fixture::stopped_before_run);
    CHECK(!session.IsConnected());
    session.Stop(false); // repeated stop remains safe
    ++cases;
  }
  // Stop can also win before the worker has entered connect at all.
  for (int iteration = 0; iteration < 50; ++iteration) {
    native_fixture::Reset();
    OpenVpn3CoreSession session;
    CHECK(session.Start(Profile(), "offline.alias", &callbacks));
    session.Stop(false);
    CHECK(native_fixture::stop_observed);
    ++cases;
  }
  {
    native_fixture::Reset();
    native_fixture::throw_connect = true;
    callbacks.throw_state = false;
    OpenVpn3CoreSession session;
    CHECK(session.Start(Profile(), "offline.alias", &callbacks));
    callbacks.throw_state = true;
    session.Stop(false); // reporting failures cannot escape the worker
    callbacks.throw_state = false;
    CHECK(!session.IsConnected());
    ++cases;
  }
  {
    native_fixture::Reset();
    native_fixture::throw_eval = true;
    OpenVpn3CoreSession session;
    try { session.Start(Profile(), "offline.alias", &callbacks); CHECK(false); }
    catch (const std::runtime_error&) {}
    session.Stop(false); // partially initialized client remains cleanable
    ++cases;
  }
  // A rejected evaluation keeps the stop token without a client: neither Stop
  // nor the next Start may look for a client behind it.
  {
    native_fixture::Reset();
    native_fixture::reject_eval = true;
    OpenVpn3CoreSession session;
    CHECK(!session.Start(Profile(), "offline.alias", &callbacks));
    CHECK(!session.IsConnected());
    session.Stop(false);
    CHECK(!session.Start(Profile(), "offline.alias", &callbacks));
    native_fixture::reject_eval = false;
    CHECK(session.Start(Profile(), "offline.alias", &callbacks));
    session.Stop(false);
    CHECK(native_fixture::stop_observed && !session.IsConnected());
    ++cases;
  }
  // Start itself cleans what a failed Start left, and stops a running worker.
  {
    native_fixture::Reset();
    native_fixture::throw_eval = true;
    OpenVpn3CoreSession session;
    try { session.Start(Profile(), "offline.alias", &callbacks); CHECK(false); }
    catch (const std::runtime_error&) {}
    native_fixture::throw_eval = false;
    CHECK(session.Start(Profile(), "offline.alias", &callbacks));
    CHECK(session.Start(Profile(), "offline.alias", &callbacks));
    session.Stop(false);
    CHECK(native_fixture::stop_observed && !session.IsConnected());
    ++cases;
  }
  // The production pacing: Core ticks every second, 15 silent seconds while
  // connected make a stall, and a stop gets 3 s on its own before the
  // transport is shut down, well inside the 10 s Android waits for it.
  {
    const CoreTimings timings;
    CHECK(timings.tick == 1000ms && timings.stall_checks == 15 && timings.stop_grace == 3000ms);
    ++cases;
  }
  // A socket we cannot duplicate must never reach the blocking send. This
  // applies to the first transport and to its replacement. In the latter
  // case the previous duplicate must already be closed before Stop.
  for (const int fd : {native_fixture::replaced_socket, native_fixture::protected_socket}) {
    native_fixture::Reset();
    native_fixture::fail_duplicate_for = fd;
    native_fixture::hold_send = true;
    Recorder recorder;
    OpenVpn3CoreSession session;
    CHECK(session.Start(Profile(), "offline.alias", &recorder));
    CHECK(recorder.WaitFor("error/openvpn_core_status_error", 2s));
    CHECK(!recorder.Seen("connected/connected") && !session.IsConnected());
    {
      std::lock_guard<std::mutex> lock(native_fixture::mutex);
      CHECK(native_fixture::duplicates_open == 0);
    }
    auto stopped = std::async(std::launch::async, [&] { session.Stop(false); });
    CHECK(stopped.wait_for(2s) == std::future_status::ready);
    stopped.get();
    CHECK(!native_fixture::transport_shutdown && native_fixture::duplicates_open == 0);

    // The failed transport leaves the same session available for another call.
    native_fixture::Reset();
    native_fixture::tick = true;
    CHECK(session.Start(Profile(), "offline.alias", &recorder));
    CHECK(recorder.WaitFor("connected/connected", 2s));
    CHECK(session.IsConnected());
    session.Stop(false);
    CHECK(native_fixture::stop_observed && native_fixture::duplicates_open == 0);
    ++cases;
  }
  // The 13 November freeze: a connected worker blocked in a synchronous send
  // whose socket never drains ignores the stop token. Stop must shut the
  // protected transport down to wake it, join it, and close its duplicate.
  {
    native_fixture::Reset();
    native_fixture::hold_send = true;
    Recorder recorder;
    CoreTimings timings;
    timings.stall_checks = 1000;  // Keep stall reports out of this case.
    timings.stop_grace = 100ms;
    OpenVpn3CoreSession session(timings);
    CHECK(session.Start(Profile(), "offline.alias", &recorder));
    CHECK(recorder.WaitFor("connected/connected", 2s));
    CHECK(session.IsConnected());
    {
      // The replaced transport's duplicate is already closed: only the current one is kept.
      std::lock_guard<std::mutex> lock(native_fixture::mutex);
      CHECK(native_fixture::duplicates_open == 1);
    }
    auto stopped = std::async(std::launch::async, [&] { session.Stop(false); });
    // Without the shutdown, Stop waits on the worker forever.
    CHECK(stopped.wait_for(5s) == std::future_status::ready);
    stopped.get();
    CHECK(native_fixture::transport_shutdown);
    CHECK(native_fixture::duplicates_open == 0);
    CHECK(!session.IsConnected());
    ++cases;
  }
  // The same worker, left alone while connected: it stops ticking, and the
  // session reports a recoverable interruption once instead of staying
  // "connected" with a tunnel that carries nothing. The stop that recovery
  // then requests shuts the transport down at once, without the grace.
  {
    native_fixture::Reset();
    native_fixture::hold_send = true;
    Recorder recorder;
    CoreTimings timings;
    timings.tick = 10ms;
    timings.stall_checks = 50;
    timings.stop_grace = 5s;
    OpenVpn3CoreSession session(timings);
    CHECK(session.Start(Profile(), "offline.alias", &recorder));
    CHECK(recorder.WaitFor("connected/connected", 2s));
    CHECK(recorder.WaitFor("error/openvpn_reconnect_required", 5s));
    CHECK(!session.IsConnected());
    const auto stop_started = std::chrono::steady_clock::now();
    session.Stop(false);
    CHECK(std::chrono::steady_clock::now() - stop_started < 2s);
    CHECK(native_fixture::transport_shutdown && native_fixture::duplicates_open == 0);
    ++cases;
  }
  // A handshake longer than the stall limit, without a tick, is not a stall,
  // and it must not end the watch: the stall that follows is still reported.
  {
    native_fixture::Reset();
    native_fixture::hold_send = true;
    native_fixture::connect_delay_ms = 800;
    Recorder recorder;
    CoreTimings timings;
    timings.tick = 10ms;
    timings.stall_checks = 50;
    timings.stop_grace = 100ms;
    OpenVpn3CoreSession session(timings);
    CHECK(session.Start(Profile(), "offline.alias", &recorder));
    CHECK(recorder.WaitFor("connected/connected", 3s));
    CHECK(recorder.WaitFor("error/openvpn_reconnect_required", 5s));
    session.Stop(false);
    CHECK(native_fixture::transport_shutdown && native_fixture::duplicates_open == 0);
    ++cases;
  }
  // A healthy worker ticks at the period the session asked Core for: never
  // reported as stalled, and stopped by the token without any shutdown.
  {
    native_fixture::Reset();
    native_fixture::tick = true;
    Recorder recorder;
    CoreTimings timings;
    timings.tick = 10ms;
    timings.stall_checks = 50;
    timings.stop_grace = 2s;
    OpenVpn3CoreSession session(timings);
    CHECK(session.Start(Profile(), "offline.alias", &recorder));
    CHECK(native_fixture::clock_tick_ms == 10);
    CHECK(recorder.WaitFor("connected/connected", 2s));
    std::this_thread::sleep_for(800ms);
    CHECK(!recorder.Seen("error/openvpn_reconnect_required"));
    CHECK(session.IsConnected());
    session.Stop(false);
    CHECK(native_fixture::stop_observed && !native_fixture::transport_shutdown);
    CHECK(native_fixture::duplicates_open == 0);
    ++cases;
  }
  // Every event type of the pinned Core, with its real name and flags. Core
  // reconnects by itself after a nonfatal error: the adapter must report it as
  // recoverable, or a tunnel Core would keep is ended with its interface. A
  // new type of a later Core is judged here too.
  {
    int recoverable = 0, fatal = 0;
    for (const auto& event : core_events::All()) {
      if (!event.error) continue;
      const std::string reported = Reported(event);
      if (event.fatal) {
        CHECK(reported.starts_with("error/") && reported != "error/openvpn_reconnect_required");
        ++fatal;
        continue;
      }
      // Raised only by Core's macOS and Windows interfaces (tun/mac, tun/win).
      if (event.name == "TUN_ERROR") {
        CHECK(reported == "error/tun_failed");
        continue;
      }
      if (reported != "error/openvpn_reconnect_required") {
        std::cerr << event.name << " reported as " << reported << '\n';
        CHECK(false);
      }
      ++recoverable;
    }
    CHECK(recoverable == 2 && fatal > 20);
    ++cases;
  }
  // A RESTART is judged by its reason. The server's own (its clean stop sends
  // none) is an interruption; the one Core writes itself when it refuses a
  // pushed option would only be refused again.
  {
    for (const char* message : {"RESTART", "RESTART,", "RESTART,[P]:", "RESTART,server maintenance",
                                "RESTART,option rejected pushed option"}) {
      CHECK(Reported(core_events::ForHaltRestart(message)) == "error/openvpn_reconnect_required");
      ++cases;
    }
    CHECK(Reported(core_events::ForHaltRestart("RESTART,rejected pushed option: cipher BF-CBC")) ==
          "error/openvpn_client_restart");
    ++cases;
    CHECK(Reported(core_events::ForHaltRestart("HALT,rejected pushed option")) ==
          "error/openvpn_client_halted");
    ++cases;
  }
  // The server's refusal reaches Core while the session stops. A stop that
  // follows a lost network reports it, so that the recovery ends there; the
  // user's own stop has nothing to recover and stays idle.
  for (const bool interrupted : {true, false}) {
    native_fixture::Reset();
    native_fixture::tick = true;
    native_fixture::fatal_while_stopping = "TLS_ALERT_CERTIFICATE_REVOKED";
    Recorder recorder;
    CoreTimings timings;
    timings.tick = 10ms;
    OpenVpn3CoreSession session(timings);
    CHECK(session.Start(Profile(), "offline.alias", &recorder));
    CHECK(recorder.WaitFor("connected/connected", 2s));
    session.Stop(interrupted);
    CHECK(recorder.Last() == (interrupted ? "error/tls_certificate_revoked" : "idle/disconnected"));
    CHECK(recorder.Seen("error/tls_certificate_revoked") == interrupted);
    ++cases;
  }
  {
    ::openvpn::Stop stop;
    AndroidCoreClient client(&callbacks, {}, &stop);
    CHECK(client.tun_builder_new());
    auto options = Dns();
    CHECK(client.tun_builder_set_dns_options(options)); ++cases;
    options.servers[0].transport = ::openvpn::DnsServer::Transport::Plain;
    options.servers[0].dnssec = ::openvpn::DnsServer::Security::No;
    CHECK(client.tun_builder_set_dns_options(options)); ++cases;
    for (const auto transport : {::openvpn::DnsServer::Transport::TLS, ::openvpn::DnsServer::Transport::HTTPS}) {
      options = Dns(); options.servers[0].transport = transport;
      CHECK(!client.tun_builder_set_dns_options(options)); ++cases;
    }
    for (const auto security : {::openvpn::DnsServer::Security::Yes, ::openvpn::DnsServer::Security::Optional}) {
      options = Dns(); options.servers[0].dnssec = security;
      CHECK(!client.tun_builder_set_dns_options(options)); ++cases;
    }
    options = Dns(); options.search_domains.push_back({"example.test"});
    CHECK(!client.tun_builder_set_dns_options(options)); ++cases;
    options = Dns(); options.servers[0].domains.push_back({"example.test"});
    CHECK(!client.tun_builder_set_dns_options(options)); ++cases;
    options = Dns(); options.servers[0].sni = "resolver.example.test";
    CHECK(!client.tun_builder_set_dns_options(options)); ++cases;
    options = Dns(); options.servers[0].addresses[0].port = 853;
    CHECK(!client.tun_builder_set_dns_options(options)); ++cases;
    options = Dns(); options.servers[0].addresses[0].address = "2001:db8::53";
    CHECK(!client.tun_builder_set_dns_options(options)); ++cases;
    options = Dns(); options.servers[0].addresses.assign(33, {"192.0.2.53", 0});
    CHECK(!client.tun_builder_set_dns_options(options)); ++cases;
    options = Dns(); options.servers[0].addresses.clear();
    CHECK(!client.tun_builder_set_dns_options(options)); ++cases;
    // Even a caller that ignores a rejected DNS policy cannot establish a
    // complete plan using the DNS values from a preceding accepted callback.
    CHECK(client.tun_builder_add_address("10.0.0.2", 32, "", false, false));
    CHECK(client.tun_builder_reroute_gw(true, false, 0));
    CHECK(client.tun_builder_establish() == -1); ++cases;
    CHECK(callbacks.tun_calls == 0);
  }
  // Core gets compression off, TLS 1.2 at least, the "preferred" certificate
  // profile, and the validated text followed by the adapter's directives: the
  // validated data ciphers, any other refused. Nothing replaces the profile's
  // remote-cert-tls (no remote-cert-ku or remote-cert-eku is added).
  {
    native_fixture::Reset();
    OpenVpn3CoreSession session;
    ValidatedProfile profile = Profile();
    profile.data_ciphers = {"AES-256-GCM", "CHACHA20-POLY1305"};
    CHECK(session.Start(std::move(profile), "offline.alias", &callbacks));
    session.Stop(false);
    std::lock_guard<std::mutex> lock(native_fixture::mutex);
    CHECK(native_fixture::evaluations == 1);
    CHECK(native_fixture::compression_mode == "no");
    CHECK(native_fixture::tls_version_min == "tls_1_2");
    CHECK(native_fixture::tls_cert_profile == "preferred");
    CHECK(native_fixture::content ==
          "offline synthetic profile\n"
          "pull-filter accept \"cipher AES-256-GCM\"\n"
          "pull-filter accept \"cipher CHACHA20-POLY1305\"\n"
          "pull-filter reject cipher\n");
    ++cases;
  }
  // A profile already ending its last line keeps it as it is (LF or CRLF).
  for (const std::string ending : {"\n", "\r\n"}) {
    native_fixture::Reset();
    OpenVpn3CoreSession session;
    ValidatedProfile profile = Profile();
    profile.content += ending;
    CHECK(session.Start(std::move(profile), "offline.alias", &callbacks));
    session.Stop(false);
    std::lock_guard<std::mutex> lock(native_fixture::mutex);
    CHECK(native_fixture::content == "offline synthetic profile" + ending +
                                         "pull-filter accept \"cipher AES-256-GCM\"\n"
                                         "pull-filter reject cipher\n");
    ++cases;
  }
  // No cipher, or a name that could add a directive: refused before Core.
  for (const std::vector<std::string>& ciphers :
       {std::vector<std::string>{}, std::vector<std::string>{""},
        std::vector<std::string>{"AES-256-GCM\npull-filter accept cipher"},
        std::vector<std::string>{"AES-256-GCM\" x"}, std::vector<std::string>{"aes-256-gcm"},
        std::vector<std::string>{"AES-256-GCM", "CHACHA20 POLY1305"}}) {
    native_fixture::Reset();
    Recorder recorder;
    OpenVpn3CoreSession session;
    ValidatedProfile profile = Profile();
    profile.data_ciphers = ciphers;
    CHECK(!session.Start(std::move(profile), "offline.alias", &recorder));
    CHECK(recorder.Seen("error/profile_rejected"));
    CHECK(!session.IsConnected());
    session.Stop(false);
    std::lock_guard<std::mutex> lock(native_fixture::mutex);
    CHECK(native_fixture::evaluations == 0);
    ++cases;
  }
  std::cout << cases << " original-adapter offline cases passed\n";
  return 0;
}
