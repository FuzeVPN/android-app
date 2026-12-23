// Exercises the original JNI translation unit with a strict simulated JNIEnv.
// Every non-cleanup JNI operation checks that no exception is pending.
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdlib>
#include <future>
#include <iostream>
#include <stdexcept>
#include <unordered_set>
#ifdef _MSC_VER
// Android's single copied jni.h uses a visibility attribute unavailable to
// MSVC. Ignore that export decoration in this offline executable only.
#define __attribute__(ignored)
#endif
#include "../../main/cpp/openvpn_jni.cpp"

// Active in every build, unlike assert(): a failed check names its line and
// ends the process at once with exit code 1, from any thread, so a worker it
// leaves blocked cannot hold the run.
[[noreturn]] static void FailCheck(const char* file, int line, const char* condition) {
  std::cerr << file << ':' << line << ": CHECK failed: " << condition << std::endl;
  std::_Exit(1);
}
#define CHECK(condition) ((condition) ? void(0) : FailCheck(__FILE__, __LINE__, #condition))

using namespace fuzevpn::openvpn;
using namespace std::chrono_literals;
namespace {
struct String final : _jstring { explicit String(std::string text) : text(std::move(text)) {} std::string text; };
struct Array final : _jlongArray {};
struct Environment {
  bool pending = false;
  int globals = 0, methods = 0, strings = 0, lengths = 0, reads = 0, releases = 0, arrays = 0, stores = 0;
  int fail_global = 0, fail_class = 0, fail_method = 0, fail_string = 0, fail_length = 0, fail_read = 0, fail_array = 0, fail_store = 0;
  int java_calls = 0;
  std::unordered_set<jobject> string_refs;
  std::unordered_set<jobject> array_refs;
  void ResetFailures() {
    pending = false;
    methods = strings = lengths = reads = releases = arrays = stores = java_calls = 0;
    fail_global = fail_class = fail_method = fail_string = fail_length = fail_read = fail_array = fail_store = 0;
  }
  void NormalCall() const { CHECK(!pending && "JNI operation while an exception is pending"); }
} mock;
JNINativeInterface functions{};
JNIInvokeInterface invocation{};
JNIEnv environment{&functions};
JavaVM machine{&invocation};
_jobject callback;
_jclass callback_class;

struct Control {
  std::mutex mutex;
  std::condition_variable changed;
  std::atomic<int> starts{0}, stops{0};
  bool throw_start = false, throw_stop = false, throw_stats = false, throw_connected = false;
  bool block_stop = false, stop_entered = false, release_stop = false;
  bool stop_interrupted = false; // what the last Stop was told
} control;

class TestCore final : public CoreSession {
 public:
  bool Start(ValidatedProfile profile, std::string_view, PlatformCallbacks*) override {
    ScopedStringErase erase(profile.content);
    ++control.starts;
    if (control.throw_start) throw std::bad_alloc();
    connected_ = true;
    return true;
  }
  void Stop(bool interrupted) override {
    ++control.stops;
    control.stop_interrupted = interrupted;
    if (control.throw_stop) throw std::runtime_error("injected stop failure");
    std::unique_lock<std::mutex> lock(control.mutex);
    control.stop_entered = true;
    control.changed.notify_all();
    if (control.block_stop) control.changed.wait(lock, [] { return control.release_stop; });
    connected_ = false;
  }
  bool IsConnected() const override {
    if (control.throw_connected) throw std::runtime_error("injected proof failure");
    return connected_;
  }
  CoreStatistics Statistics() const override {
    if (control.throw_stats) throw std::bad_alloc();
    return {7, 9};
  }
 private:
  bool connected_ = false;
};

void InitializeJni() {
  functions.ExceptionCheck = [](JNIEnv*) -> jboolean { return mock.pending ? JNI_TRUE : JNI_FALSE; };
  functions.ExceptionClear = [](JNIEnv*) { mock.pending = false; };
  functions.GetJavaVM = [](JNIEnv*, JavaVM** vm) -> jint { mock.NormalCall(); *vm = &machine; return JNI_OK; };
  functions.NewGlobalRef = [](JNIEnv*, jobject value) -> jobject {
    mock.NormalCall();
    if (mock.fail_global) { mock.pending = true; return nullptr; }
    ++mock.globals; return value;
  };
  functions.DeleteGlobalRef = [](JNIEnv*, jobject) { CHECK(mock.globals > 0); --mock.globals; };
  functions.GetObjectClass = [](JNIEnv*, jobject) -> jclass {
    mock.NormalCall();
    if (mock.fail_class) { mock.pending = true; return nullptr; }
    return &callback_class;
  };
  functions.GetMethodID = [](JNIEnv*, jclass, const char*, const char*) -> jmethodID {
    mock.NormalCall();
    if (++mock.methods == mock.fail_method) { mock.pending = true; return nullptr; }
    return reinterpret_cast<jmethodID>(static_cast<uintptr_t>(mock.methods));
  };
  functions.NewStringUTF = [](JNIEnv*, const char* value) -> jstring {
    mock.NormalCall();
    if (++mock.strings == mock.fail_string) { mock.pending = true; return nullptr; }
    auto* text = new String(value);
    mock.string_refs.insert(text);
    return text;
  };
  functions.DeleteLocalRef = [](JNIEnv*, jobject value) {
    if (mock.string_refs.erase(value)) delete static_cast<String*>(value);
    if (mock.array_refs.erase(value)) delete static_cast<Array*>(value);
  };
  functions.GetStringUTFLength = [](JNIEnv*, jstring value) -> jsize {
    mock.NormalCall();
    if (++mock.lengths == mock.fail_length) { mock.pending = true; return -1; }
    return static_cast<jsize>(static_cast<String*>(value)->text.size());
  };
  functions.GetStringUTFChars = [](JNIEnv*, jstring value, jboolean*) -> const char* {
    mock.NormalCall();
    if (++mock.reads == mock.fail_read) { mock.pending = true; return nullptr; }
    return static_cast<String*>(value)->text.c_str();
  };
  functions.ReleaseStringUTFChars = [](JNIEnv*, jstring, const char*) { ++mock.releases; };
  functions.CallVoidMethodV = [](JNIEnv*, jobject, jmethodID, va_list) { mock.NormalCall(); ++mock.java_calls; };
  functions.CallObjectMethodV = [](JNIEnv*, jobject, jmethodID, va_list) -> jobject { mock.NormalCall(); ++mock.java_calls; return nullptr; };
  functions.CallIntMethodV = [](JNIEnv*, jobject, jmethodID, va_list) -> jint { mock.NormalCall(); ++mock.java_calls; return -1; };
  functions.CallBooleanMethodV = [](JNIEnv*, jobject, jmethodID, va_list) -> jboolean { mock.NormalCall(); ++mock.java_calls; return JNI_TRUE; };
  functions.NewLongArray = [](JNIEnv*, jsize) -> jlongArray {
    mock.NormalCall();
    if (++mock.arrays == mock.fail_array) { mock.pending = true; return nullptr; }
    auto* array = new Array(); mock.array_refs.insert(array); return array;
  };
  functions.SetLongArrayRegion = [](JNIEnv*, jlongArray, jsize, jsize, const jlong*) {
    mock.NormalCall(); if (++mock.stores == mock.fail_store) mock.pending = true;
  };
  functions.FindClass = [](JNIEnv*, const char*) -> jclass { mock.NormalCall(); return &callback_class; };
  functions.ThrowNew = [](JNIEnv*, jclass, const char* text) -> jint {
    mock.NormalCall(); CHECK(std::string_view(text) == "openvpn_native_state_unavailable"); mock.pending = true; return JNI_OK;
  };
  functions.RegisterNatives = [](JNIEnv*, jclass, const JNINativeMethod*, jint) -> jint { mock.NormalCall(); return JNI_OK; };
  invocation.GetEnv = [](JavaVM*, void** env, jint) -> jint { *env = &environment; return JNI_OK; };
  invocation.AttachCurrentThread = [](JavaVM*, JNIEnv** env, void*) -> jint { *env = &environment; return JNI_OK; };
  invocation.DetachCurrentThread = [](JavaVM*) -> jint { return JNI_OK; };
}

// Inline blocks hold PEM only (A12-openvpn-native-01); the key body is the
// base64 of "offline-synthetic-placeholder".
const std::string synthetic_key("-----BEGIN OpenVPN tls-crypt-v2 client key-----\nb2ZmbGluZS1zeW50aGV0aWMtcGxhY2Vob2xkZXI=\n-----END OpenVPN tls-crypt-v2 client key-----");
String profile("client\ndev tun\nproto udp4\nremote 192.0.2.1 1194\nnobind\nremote-cert-tls server\nverify-x509-name server.example name\nEXTERNAL_PKI true\nAUTOLOGIN true\nauth-nocache\nallow-compression no\nblock-ipv6\ndata-ciphers AES-256-GCM\ndhcp-option DNS 192.0.2.53\n<ca>\n-----BEGIN CERTIFICATE-----\nAAAAAAAA\n-----END CERTIFICATE-----\n</ca>\n<tls-crypt-v2>\n" + synthetic_key + "\n</tls-crypt-v2>\n");
String alias("offline.alias"), empty("");
bool Start(jlong handle) { return NativeStart(&environment, nullptr, handle, &profile, &alias, &empty, &empty) == JNI_TRUE; }
jlong Create() {
  const jlong handle = NativeCreate(&environment, nullptr, &callback);
  CHECK(handle != 0); return handle;
}
void Destroy(jlong handle) {
  CHECK(NativeDestroy(&environment, nullptr, handle) == JNI_TRUE);
  CHECK(!FindSession(handle));
  CHECK(!mock.pending && mock.globals == 0 && mock.string_refs.empty() && mock.array_refs.empty());
}
}

namespace fuzevpn::openvpn {
bool IsCoreAvailable() { return true; }
std::unique_ptr<CoreSession> CreateCoreSession() { return std::make_unique<TestCore>(); }
}

int main() {
  InitializeJni();
  int cases = 0;
  CHECK(JNI_OnLoad(&machine, nullptr) == JNI_VERSION_1_6);
  mock.fail_global = 1;
  CHECK(NativeCreate(&environment, nullptr, &callback) == 0);
  CHECK(!mock.pending && mock.globals == 0); ++cases;
  mock.ResetFailures(); mock.fail_class = 1;
  CHECK(NativeCreate(&environment, nullptr, &callback) == 0);
  CHECK(!mock.pending && mock.globals == 0); ++cases;
  for (int failure = 1; failure <= 5; ++failure) {
    mock.ResetFailures(); mock.fail_method = failure;
    CHECK(NativeCreate(&environment, nullptr, &callback) == 0);
    CHECK(mock.methods == failure && !mock.pending && mock.globals == 0); ++cases;
  }
  for (int failure = 1; failure <= 2; ++failure) {
    mock.ResetFailures();
    { JniPlatformCallbacks callbacks(&environment, &callback);
      mock.fail_string = failure;
      callbacks.OnCoreState("error", "offline_failure");
      CHECK(mock.strings == failure && !mock.pending && mock.string_refs.empty());
      CHECK(mock.java_calls == 0);
    }
    CHECK(mock.globals == 0); ++cases;
  }
  for (int failure = 1; failure <= 5; ++failure) {
    mock.ResetFailures();
    { JniPlatformCallbacks callbacks(&environment, &callback);
      mock.fail_string = failure;
      CHECK(!callbacks.PkiSign("offline.alias", "AAAA", "ECDSA", "SHA256", ""));
      CHECK(mock.strings == failure && !mock.pending && mock.string_refs.empty() && mock.java_calls == 0);
    }
    CHECK(mock.globals == 0); ++cases;
  }
  for (bool length_failure : {false, true}) {
    for (int failure = 1; failure <= 4; ++failure) {
      mock.ResetFailures(); const auto handle = Create(); const int starts = control.starts;
      if (length_failure) mock.fail_length = failure; else mock.fail_read = failure;
      CHECK(!Start(handle));
      CHECK(!mock.pending && control.starts == starts);
      CHECK(mock.lengths == failure);
      CHECK(mock.reads == (length_failure ? failure - 1 : failure));
      CHECK(mock.releases == failure - 1);
      mock.ResetFailures(); Destroy(handle); ++cases;
    }
  }
  for (bool store_failure : {false, true}) {
    mock.ResetFailures(); const auto handle = Create(); CHECK(Start(handle));
    if (store_failure) mock.fail_store = 1; else mock.fail_array = 1;
    CHECK(NativeStatistics(&environment, nullptr, handle) == nullptr);
    CHECK(!mock.pending && mock.array_refs.empty());
    CHECK(mock.stores == (store_failure ? 1 : 0));
    mock.ResetFailures(); Destroy(handle); ++cases;
  }
  {
    mock.ResetFailures(); const auto handle = Create();
    control.throw_start = true; CHECK(!Start(handle)); control.throw_start = false;
    CHECK(!mock.pending && mock.reads == mock.releases);
    Destroy(handle); ++cases;
  }
  {
    mock.ResetFailures(); const auto handle = Create(); CHECK(Start(handle));
    control.throw_stats = true;
    CHECK(NativeStatistics(&environment, nullptr, handle) == nullptr);
    control.throw_stats = false;
    control.throw_connected = true;
    CHECK(NativeIsConnected(&environment, nullptr, handle) == JNI_FALSE);
    CHECK(mock.pending); // managed exception preserves unknown proof semantics
    control.throw_connected = false; mock.pending = false;
    Destroy(handle); ++cases;
  }
  {
    mock.ResetFailures(); const auto handle = Create(); CHECK(Start(handle));
    control.throw_stop = true;
    CHECK(NativeDestroy(&environment, nullptr, handle) == JNI_FALSE);
    CHECK(FindSession(handle));
    const int starts = control.starts;
    CHECK(!Start(handle)); CHECK(control.starts == starts);
    control.throw_stop = false;
    Destroy(handle); ++cases;
  }
  {
    // Before any Destroy a handle is busy while started and reusable after Stop.
    mock.ResetFailures(); const auto handle = Create(); CHECK(Start(handle));
    const int starts = control.starts;
    CHECK(!Start(handle)); CHECK(control.starts == starts);
    CHECK(mock.java_calls == 1); // session_busy; the running session is untouched
    CHECK(NativeIsConnected(&environment, nullptr, handle) == JNI_TRUE);
    CHECK(NativeStop(&environment, nullptr, handle, JNI_FALSE) == JNI_TRUE);
    CHECK(mock.java_calls == 3 && !control.stop_interrupted); // disconnecting, idle
    CHECK(NativeIsConnected(&environment, nullptr, handle) == JNI_FALSE);
    CHECK(Start(handle)); CHECK(control.starts == starts + 1);
    // The stop after an interruption Android reported says so to the core.
    CHECK(NativeStop(&environment, nullptr, handle, JNI_TRUE) == JNI_TRUE && control.stop_interrupted);
    Destroy(handle); CHECK(!control.stop_interrupted); ++cases;
  }
  {
    // A Destroy whose Stop throws on a started session: the core still answers
    // proof queries, Start is refused for good without a callback, and a later
    // Stop or Destroy stops the core again.
    mock.ResetFailures(); const auto handle = Create(); CHECK(Start(handle));
    control.throw_stop = true;
    CHECK(NativeDestroy(&environment, nullptr, handle) == JNI_FALSE);
    CHECK(mock.java_calls == 1); // disconnecting; no idle while the core runs
    CHECK(NativeIsConnected(&environment, nullptr, handle) == JNI_TRUE);
    CHECK(NativeStop(&environment, nullptr, handle, JNI_FALSE) == JNI_FALSE);
    CHECK(mock.java_calls == 2 && FindSession(handle));
    control.throw_stop = false;
    const int starts = control.starts, stops = control.stops;
    CHECK(NativeStop(&environment, nullptr, handle, JNI_FALSE) == JNI_TRUE);
    CHECK(control.stops == stops + 1 && mock.java_calls == 4); // disconnecting, idle
    CHECK(NativeIsConnected(&environment, nullptr, handle) == JNI_FALSE);
    CHECK(!Start(handle)); CHECK(control.starts == starts && mock.java_calls == 4);
    CHECK(NativeStop(&environment, nullptr, handle, JNI_FALSE) == JNI_TRUE);
    CHECK(control.stops == stops + 2 && mock.java_calls == 4);
    Destroy(handle);
    CHECK(control.stops == stops + 3 && mock.java_calls == 4); ++cases;
  }
  {
    // The same refusal when the session was never started: nothing is emitted.
    mock.ResetFailures(); const auto handle = Create();
    control.throw_stop = true;
    CHECK(NativeDestroy(&environment, nullptr, handle) == JNI_FALSE);
    control.throw_stop = false;
    const int starts = control.starts;
    CHECK(FindSession(handle) && !Start(handle)); CHECK(control.starts == starts);
    CHECK(NativeIsConnected(&environment, nullptr, handle) == JNI_FALSE);
    CHECK(mock.java_calls == 0);
    Destroy(handle);
    CHECK(mock.java_calls == 0); ++cases;
  }
  {
    mock.ResetFailures(); const auto handle = Create(); CHECK(Start(handle));
    auto retained = FindSession(handle);
    { std::lock_guard<std::mutex> lock(control.mutex);
      control.block_stop = true; control.stop_entered = control.release_stop = false;
    }
    auto destroyed = std::async(std::launch::async, [&] { return NativeDestroy(&environment, nullptr, handle); });
    { std::unique_lock<std::mutex> lock(control.mutex);
      CHECK(control.changed.wait_for(lock, 2s, [] { return control.stop_entered; }));
    }
    CHECK(destroyed.wait_for(0ms) == std::future_status::timeout);
    CHECK(FindSession(handle)); // no early removal/proof while Stop is pending
    { std::lock_guard<std::mutex> lock(control.mutex); control.release_stop = true; control.changed.notify_all(); }
    CHECK(destroyed.wait_for(2s) == std::future_status::ready);
    CHECK(destroyed.get() == JNI_TRUE && !FindSession(handle));
    const int starts = control.starts;
    CHECK(!retained->Start(profile.text, alias.text, {})); CHECK(control.starts == starts);
    retained.reset(); control.block_stop = false;
    CHECK(mock.globals == 0);
    CHECK(NativeDestroy(&environment, nullptr, handle) == JNI_FALSE); // absent is no proof
    ++cases;
  }
  {
    // A Stop that cannot finish (a Core worker stuck in its transport) holds
    // the session. The proof and statistics queries still answer within their
    // bound, as not connected, instead of holding their caller with it.
    mock.ResetFailures(); const auto handle = Create(); CHECK(Start(handle));
    { std::lock_guard<std::mutex> lock(control.mutex);
      control.block_stop = true; control.stop_entered = control.release_stop = false;
    }
    auto stopped = std::async(std::launch::async, [&] { return NativeStop(&environment, nullptr, handle, JNI_FALSE); });
    { std::unique_lock<std::mutex> lock(control.mutex);
      CHECK(control.changed.wait_for(lock, 2s, [] { return control.stop_entered; }));
    }
    auto connected = std::async(std::launch::async, [&] { return NativeIsConnected(&environment, nullptr, handle); });
    CHECK(connected.wait_for(5s) == std::future_status::ready);
    CHECK(connected.get() == JNI_FALSE);
    auto counters = std::async(std::launch::async, [&] { return NativeStatistics(&environment, nullptr, handle); });
    CHECK(counters.wait_for(5s) == std::future_status::ready);
    const jlongArray zeros = counters.get();
    CHECK(zeros != nullptr);
    functions.DeleteLocalRef(&environment, zeros);
    { std::lock_guard<std::mutex> lock(control.mutex); control.release_stop = true; control.changed.notify_all(); }
    CHECK(stopped.wait_for(2s) == std::future_status::ready);
    CHECK(stopped.get() == JNI_TRUE);
    control.block_stop = false;
    Destroy(handle); ++cases;
  }
  {
    std::string secret("offline temporary");
    try { ScopedStringErase erase(secret); throw std::runtime_error("injected exit"); }
    catch (const std::runtime_error&) {}
    CHECK(secret.empty()); ++cases;
  }
  // Validation still accepts a nonempty synthetic TLS container and rejects a
  // whitespace-only one; validation no longer needs to copy that container.
  {
    ProfileFailure failure{};
    CHECK(ProfileValidator::Validate(profile.text, alias.text, &failure));
    auto whitespace = profile.text;
    const auto at = whitespace.find(synthetic_key);
    whitespace.replace(at, synthetic_key.size(), " \t ");
    CHECK(!ProfileValidator::Validate(whitespace, alias.text, &failure));
    CHECK(failure == ProfileFailure::kInvalidTlsCryptV2); ++cases;
    // The 8 KiB bound counts every container line plus its newline: 48-byte
    // BEGIN, 124 base64 lines of 65 bytes, a last line, then the 46-byte END.
    // PEM lines stay below Core's 512-byte line limit.
    const auto sized = [](size_t last) {
      std::string key = "-----BEGIN OpenVPN tls-crypt-v2 client key-----\n";
      for (int line = 0; line < 124; ++line) key += std::string(64, 'x') + "\n";
      return key + std::string(last, 'x') + "\n-----END OpenVPN tls-crypt-v2 client key-----";
    };
    auto maximum = profile.text;
    maximum.replace(at, synthetic_key.size(), sized(37));  // 8192 bytes
    CHECK(ProfileValidator::Validate(maximum, alias.text, &failure)); ++cases;
    auto oversized = profile.text;
    oversized.replace(at, synthetic_key.size(), sized(38));  // 8193 bytes
    CHECK(!ProfileValidator::Validate(oversized, alias.text, &failure));
    CHECK(failure == ProfileFailure::kInvalidTlsCryptV2); ++cases;
  }
  {
    // No TUN on this host: no name, and no Java string is ever made.
    mock.ResetFailures();
    CHECK(NativeTunInterfaceName(&environment, nullptr, -1) == nullptr);
    CHECK(NativeTunInterfaceName(&environment, nullptr, 0) == nullptr);
    CHECK(NativeTunInterfaceName(nullptr, nullptr, 0) == nullptr);
    CHECK(!mock.pending && mock.strings == 0); ++cases;
  }
  CHECK(sessions.empty() && !mock.pending && mock.globals == 0 && mock.string_refs.empty() && mock.array_refs.empty());
  std::cout << cases << " original-JNI injected failure/lifecycle cases passed\n";
  return 0;
}
