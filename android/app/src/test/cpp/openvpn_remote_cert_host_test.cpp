// SPDX-License-Identifier: MPL-2.0
//
// CVE-2026-106017 regression (audit F3, 26 November 2026): the server
// certificate checks behind "remote-cert-tls server", run against the pinned
// OpenVPN 3 Core (upstream 28469efe with the series of patches/openvpn3) and a
// host OpenSSL 3 library, on the certificates that series adds to
// openvpn3-core/test/ssl (gen-ku-certs.sh, all signed by test/ssl/ca.crt).
//
// FuzeVPN nodes present keyUsage digitalSignature only and extendedKeyUsage
// serverAuth only: test/ssl/server-ds.crt has exactly these, but the series
// keeps no key for it. The profile says "remote-cert-tls server" and
// "verify-x509-name <node> name"; the adapter adds no remote-cert-ku/-eku.
//
//  1. The OpenSSL checks themselves (static since upstream 96feb82c; UNIT_TEST
//     exposes them as check_x509_cert_ku/eku), on each certificate.
//  2. Full TLS handshakes whose client is configured by SSLConfigAPI::load(),
//     as Core configures its client from the profile: before the series,
//     load() discarded remote-cert-tls and every server below was accepted.
//     The node shape is served by a certificate issued here, as
//     gen-ku-certs.sh issues server-ds.crt, with an ephemeral P-256 key.
//
//  3. CVE-2026-126707 and CVE-2026-126709 (upstream 1a3a49cf): the epoch data
//     format, which a server can turn on, hands nothing on when a packet fails
//     to decrypt and survives a packet without a 32 bit op (DATA_V1).
//
// Offline: public upstream test identities, in-memory TLS, no network.
#include <sstream>

namespace capture {
// Core's log, read by the handshake checks for its VERIFY FAIL reason.
inline std::ostringstream log;
}  // namespace capture
#define OPENVPN_LOG_STREAM capture::log
#include <openvpn/log/logsimple.hpp>

#include <openvpn/io/io.hpp>
#include <openvpn/common/file.hpp>
#include <openvpn/common/options.hpp>
#include <openvpn/crypto/cryptoalgs.hpp>
#include <openvpn/crypto/cryptodcsel.hpp>
#include <openvpn/crypto/data_epoch.cpp>
#include <openvpn/crypto/packet_id_data.hpp>
#include <openvpn/init/initprocess.hpp>
#include <openvpn/ssl/kuparse.hpp>
#include <openvpn/ssl/sslchoose.hpp>

#include <openssl/evp.h>
#include <openssl/pem.h>
#include <openssl/x509v3.h>

#include <cstring>
#include <exception>
#include <iostream>
#include <memory>
#include <stdexcept>
#include <string>
#include <utility>
#include <vector>

namespace {

using namespace openvpn;

int checks = 0;
int failures = 0;
std::string fixtures;

void Check(bool condition, const std::string& label) {
  ++checks;
  if (condition) return;
  ++failures;
  std::cout << "FAIL " << label << "\n";
}

std::string Fixture(const std::string& name) { return read_text(fixtures + name); }

bool KeyUsageOk(const std::vector<unsigned int>& ku, const std::string& name) {
  return SSLLib::SSLAPI::check_x509_cert_ku(ku, Fixture(name + ".crt"));
}

bool ExtendedKeyUsageOk(const std::string& eku, const std::string& name) {
  return SSLLib::SSLAPI::check_x509_cert_eku(eku, Fixture(name + ".crt"));
}

const std::string kServerAuth = "TLS Web Server Authentication";
const std::vector<unsigned int> kRequired{KUParse::KU_REQUIRED};

void CertificateChecks() {
  // What load() keeps from the production profile's directive.
  std::vector<unsigned int> ku;
  std::string eku;
  KUParse::remote_cert(OptionList::parse_from_config_static("remote-cert-tls server\n", nullptr), "", ku, eku);
  Check(ku == kRequired && eku == kServerAuth, "remote-cert-tls server does not require KU and server EKU");

  // A FuzeVPN node certificate passes both halves; one without the server
  // usage fails, whatever its key usage.
  Check(KeyUsageOk(ku, "server-ds") && ExtendedKeyUsageOk(eku, "server-ds"),
        "digitalSignature-only serverAuth certificate (node shape) refused");
  for (const char* name : {"server-clienteku", "server-noeku", "server-anyeku", "client-eku", "client"}) {
    Check(!ExtendedKeyUsageOk(eku, name), std::string(name) + " accepted as a TLS server");
  }
  Check(!KeyUsageOk(ku, "server-noku"), "certificate without a key usage extension accepted");

  // KU_REQUIRED only needs the extension (OpenVPN 2.x rule).
  for (const char* name : {"server", "server-ds", "server-a8", "server-noeku", "server-anyeku", "server-clienteku",
                           "client-eku"}) {
    Check(KeyUsageOk(kRequired, name), std::string(name) + ": key usage extension not recognised");
  }
  Check(!KeyUsageOk(kRequired, "client"), "client.crt (no key usage) accepted");
  // The rule 96feb82c replaced required a key usage equal to a0 or 88, which
  // refuses the node shape: that is why the two upstream commits go together.
  Check(!KeyUsageOk({0xa0, 0x88}, "server-ds"), "digitalSignature-only certificate matches a0/88");
  Check(KeyUsageOk({0xa0, 0x88}, "server") && KeyUsageOk({0x80}, "server-ds"),
        "remote-cert-ku values do not match by bits");
  Check(!KeyUsageOk({0}, "server"), "remote-cert-ku 0 matches a certificate");

  // The extended key usage matches by name or by OID.
  for (const char* name : {"server", "server-ds", "server-a8", "server-noku"}) {
    Check(ExtendedKeyUsageOk(kServerAuth, name), std::string(name) + ": server EKU not recognised by name");
  }
  Check(ExtendedKeyUsageOk("1.3.6.1.5.5.7.3.1", "server-ds"), "server EKU not recognised by OID");
  Check(!ExtendedKeyUsageOk("1.3.6.1.5.5.7.3.1", "server-clienteku"), "clientAuth certificate matches serverAuth OID");
}

// A certificate and its private key, in PEM.
struct Identity {
  std::string cert;
  std::string key;
};

Identity FixtureIdentity(const std::string& name) { return {Fixture(name + ".crt"), Fixture(name + ".key")}; }

struct OpenSslFree {
  void operator()(BIO* bio) const { BIO_free(bio); }
  void operator()(EVP_PKEY* key) const { EVP_PKEY_free(key); }
  void operator()(X509* cert) const { X509_free(cert); }
  void operator()(X509_EXTENSION* extension) const { X509_EXTENSION_free(extension); }
};
template <typename T>
using Owned = std::unique_ptr<T, OpenSslFree>;

// A read-only BIO over `text`, which must outlive it (no copy is made).
Owned<BIO> ReadBio(const std::string& text) {
  return Owned<BIO>(BIO_new_mem_buf(text.data(), static_cast<int>(text.size())));
}

std::string BioText(BIO* bio) {
  char* data = nullptr;
  const long size = BIO_get_mem_data(bio, &data);
  return size > 0 && data ? std::string(data, static_cast<size_t>(size)) : std::string();
}

const std::string kNodeName = "Test-Node-DS";

// The node shape in a certificate that can serve a handshake: issued by
// test/ssl/ca.crt / ca.key with the CA's validity period and the extensions
// gen-ku-certs.sh gives server-ds.crt (keyUsage digitalSignature,
// extendedKeyUsage serverAuth), to a fresh P-256 key.
Identity NodeShapedServer() {
  const std::string ca_pem = Fixture("ca.crt");
  const std::string ca_key_pem = Fixture("ca.key");
  const Owned<BIO> ca_bio = ReadBio(ca_pem);
  const Owned<BIO> ca_key_bio = ReadBio(ca_key_pem);
  const Owned<X509> ca(ca_bio ? PEM_read_bio_X509(ca_bio.get(), nullptr, nullptr, nullptr) : nullptr);
  const Owned<EVP_PKEY> ca_key(ca_key_bio ? PEM_read_bio_PrivateKey(ca_key_bio.get(), nullptr, nullptr, nullptr)
                                          : nullptr);
  const Owned<EVP_PKEY> key(EVP_PKEY_Q_keygen(nullptr, nullptr, "EC", "P-256"));
  const Owned<X509> cert(X509_new());
  if (!ca || !ca_key || !key || !cert) {
    throw std::runtime_error("node-shaped certificate: cannot load the test CA or generate a P-256 key");
  }

  X509_NAME* subject = X509_get_subject_name(cert.get());
  const auto text = [](const std::string& value) { return reinterpret_cast<const unsigned char*>(value.c_str()); };
  bool issued = X509_set_version(cert.get(), X509_VERSION_3) == 1 &&
                ASN1_INTEGER_set(X509_get_serialNumber(cert.get()), 0x4e6f6465) == 1 &&
                X509_set_issuer_name(cert.get(), X509_get_subject_name(ca.get())) == 1 &&
                X509_NAME_add_entry_by_txt(subject, "O", MBSTRING_ASC, text("OpenVPN-TEST"), -1, -1, 0) == 1 &&
                X509_NAME_add_entry_by_txt(subject, "CN", MBSTRING_ASC, text(kNodeName), -1, -1, 0) == 1 &&
                X509_set1_notBefore(cert.get(), X509_get0_notBefore(ca.get())) == 1 &&
                X509_set1_notAfter(cert.get(), X509_get0_notAfter(ca.get())) == 1 &&
                X509_set_pubkey(cert.get(), key.get()) == 1;
  X509V3_CTX context{};
  X509V3_set_ctx(&context, ca.get(), cert.get(), nullptr, nullptr, 0);
  const std::pair<int, const char*> extensions[] = {{NID_basic_constraints, "CA:FALSE"},
                                                    {NID_subject_key_identifier, "hash"},
                                                    {NID_authority_key_identifier, "keyid"},
                                                    {NID_key_usage, "digitalSignature"},
                                                    {NID_ext_key_usage, "serverAuth"}};
  for (const auto& [nid, value] : extensions) {
    const Owned<X509_EXTENSION> extension(issued ? X509V3_EXT_conf_nid(nullptr, &context, nid, value) : nullptr);
    issued = extension && X509_add_ext(cert.get(), extension.get(), -1) == 1;
  }
  issued = issued && X509_sign(cert.get(), ca_key.get(), EVP_sha256()) > 0;

  const Owned<BIO> cert_pem(BIO_new(BIO_s_mem()));
  const Owned<BIO> key_pem(BIO_new(BIO_s_mem()));
  issued = issued && cert_pem && key_pem && PEM_write_bio_X509(cert_pem.get(), cert.get()) == 1 &&
           PEM_write_bio_PrivateKey(key_pem.get(), key.get(), nullptr, nullptr, 0, nullptr, nullptr) == 1;
  if (!issued) throw std::runtime_error("node-shaped certificate: cannot issue it");
  // The shape is checked, not assumed: exactly digitalSignature, exactly serverAuth.
  Check(X509_get_key_usage(cert.get()) == static_cast<uint32_t>(KU_DIGITAL_SIGNATURE) &&
            X509_get_extended_key_usage(cert.get()) == static_cast<uint32_t>(XKU_SSL_SERVER),
        "issued node-shaped certificate does not have exactly KU digitalSignature and EKU serverAuth");
  return {BioText(cert_pem.get()), BioText(key_pem.get())};
}

std::string Profile(const std::string& directives, const Identity& identity) {
  return directives + "<ca>\n" + Fixture("ca.crt") + "</ca>\n<cert>\n" + identity.cert + "</cert>\n<key>\n" +
         identity.key + "</key>\n";
}

// One TLS endpoint configured from a profile by SSLConfigAPI::load(); a
// "client" directive makes it the client.
struct Endpoint {
  explicit Endpoint(const std::string& profile) : config(new SSLLib::SSLAPI::Config) {
    config->set_frame(Frame::Ptr(new Frame(Frame::Context(128, 4096, 4096 - 128, 0, 16, BufAllocFlags::NO_FLAGS))));
    config->set_rng(StrongRandomAPI::Ptr(new SSLLib::RandomAPI()));
    config->load(OptionList::parse_from_config_static(profile, nullptr), SSLConfigAPI::LF_PARSE_MODE);
    factory = config->new_factory();
    ssl = factory->ssl();
  }
  SSLLib::SSLAPI::Config::Ptr config;
  SSLFactoryAPI::Ptr factory;
  SSLAPI::Ptr ssl;
  std::string received;
};

// Moves pending ciphertext from one endpoint to the other; reading drives the
// handshake.
bool Deliver(Endpoint& from, Endpoint& to) {
  bool moved = false;
  while (from.ssl->read_ciphertext_ready()) {
    to.ssl->write_ciphertext(from.ssl->read_ciphertext());
    moved = true;
  }
  while (to.ssl->read_cleartext_ready()) {
    char buffer[256];
    const auto count = to.ssl->read_cleartext(buffer, sizeof(buffer));
    if (count <= 0) break;
    to.received.append(buffer, static_cast<size_t>(count));
  }
  return moved;
}

// Handshake, then one message from client to server.
bool Connect(Endpoint& client, Endpoint& server) {
  const std::string message = "ping";
  try {
    client.ssl->start_handshake();
    server.ssl->start_handshake();
    while (Deliver(client, server) || Deliver(server, client)) {
    }
    if (client.ssl->write_cleartext_unbuffered(message.data(), message.size()) !=
        static_cast<ssize_t>(message.size())) {
      return false;
    }
    while (Deliver(client, server) || Deliver(server, client)) {
    }
  } catch (const std::exception&) {
    return false;
  }
  return server.received == message;
}

// Connects a client loading `client_directives` to a server presenting
// `server`; returns Core's log of the attempt.
std::string Attempt(const std::string& client_directives, const Identity& server_identity, bool& connected) {
  capture::log.str("");
  connected = false;
  try {
    Endpoint server(Profile("", server_identity));
    Endpoint client(Profile("client\n" + client_directives, FixtureIdentity("client")));
    connected = Connect(client, server);
  } catch (const std::exception& error) {
    capture::log << "setup failed: " << error.what() << "\n";
  }
  return capture::log.str();
}

// The same, with a server presenting test/ssl/<server_name>.crt.
std::string Attempt(const std::string& client_directives, const std::string& server_name, bool& connected) {
  return Attempt(client_directives, FixtureIdentity(server_name), connected);
}

void Handshakes() {
  SSLFactoryAPI::set_log_level(logging::LOG_LEVEL_INFO);
  const std::string bad_ku = "VERIFY FAIL -- bad X509 key usage";
  const std::string bad_eku = "VERIFY FAIL -- bad X509 extended key usage";
  bool connected = false;

  // Without the directive every server below is accepted: the refusals that
  // follow come from remote-cert-tls alone.
  for (const char* name : {"server", "server-noeku", "server-noku"}) {
    const std::string log = Attempt("", name, connected);
    Check(connected, std::string("control: no directive, ") + name + " refused: " + log);
  }

  std::string log = Attempt("remote-cert-tls server\n", "server", connected);
  Check(connected, "remote-cert-tls server refuses a serverAuth server: " + log);

  // A node-shaped server (digitalSignature only, serverAuth only) connects with
  // the production directives; its name is still checked. Before 96feb82c the
  // OpenSSL rule was a key usage equal to a0 or 88: as an explicit
  // remote-cert-ku, that rule still refuses it.
  const Identity node = NodeShapedServer();
  log = Attempt("remote-cert-tls server\n", node, connected);
  Check(connected, "remote-cert-tls server refuses a node-shaped server: " + log);
  log = Attempt("remote-cert-tls server\nverify-x509-name " + kNodeName + " name\n", node, connected);
  Check(connected, "remote-cert-tls server with verify-x509-name refuses the node it names: " + log);
  log = Attempt("remote-cert-tls server\nverify-x509-name Test-Other-Node name\n", node, connected);
  Check(!connected && log.find("VERIFY FAIL -- verify-x509-name failed") != std::string::npos,
        "verify-x509-name accepts another node's certificate: " + log);
  log = Attempt("remote-cert-tls server\nremote-cert-ku a0 88\n", node, connected);
  Check(!connected && log.find(bad_ku) != std::string::npos,
        "a key usage of a0 or 88 accepts a digitalSignature-only server: " + log);

  log = Attempt("remote-cert-tls server\n", "server-noeku", connected);
  Check(!connected, "remote-cert-tls server accepts a server without extended key usage (CVE-2026-106017)");
  Check(log.find(bad_eku) != std::string::npos, "server without EKU not refused for its EKU: " + log);

  log = Attempt("remote-cert-tls server\n", "server-noku", connected);
  Check(!connected, "remote-cert-tls server accepts a server without key usage (CVE-2026-106017)");
  Check(log.find(bad_ku) != std::string::npos, "server without KU not refused for its KU: " + log);

  // An explicit remote-cert-eku replaces the extended key usage half only.
  log = Attempt("remote-cert-tls server\nremote-cert-eku 1.3.6.1.5.5.7.3.2\n", "server", connected);
  Check(!connected && log.find(bad_eku) != std::string::npos,
        "explicit remote-cert-eku does not replace the server EKU: " + log);
  log = Attempt("remote-cert-eku 1.3.6.1.5.5.7.3.1\nremote-cert-tls server\n", "server-noku", connected);
  Check(!connected && log.find(bad_ku) != std::string::npos,
        "explicit remote-cert-eku drops the key usage half: " + log);
}

// Whatever a failed decrypt leaves in the buffer goes to the tun device.
void EpochPackets() {
  CryptoAlgs::allow_default_dc_algs<SSLLib::CryptoAPI>(nullptr, true, false);
  CryptoDCSettingsData settings;
  settings.set_cipher(CryptoAlgs::AES_256_GCM);
  settings.set_use_epoch_keys(true);
  Frame::Ptr frame(new Frame(Frame::Context(128, 2048, 64, 0, 16, BufAllocFlags::NO_FLAGS)));
  CryptoDCSelect<SSLLib::CryptoAPI> select(nullptr, frame, SessionStats::Ptr(new SessionStats), nullptr);
  const CryptoDCInstance::Ptr crypto = select.new_obj(settings)->new_obj(0);
  OpenVPNStaticKey key;  // same key both ways: the instance decrypts what it encrypts
  std::memset(key.raw_alloc(), 0x5a, OpenVPNStaticKey::KEY_SIZE);
  const unsigned int out = OpenVPNStaticKey::ENCRYPT | OpenVPNStaticKey::NORMAL;
  const unsigned int in = OpenVPNStaticKey::DECRYPT | OpenVPNStaticKey::NORMAL;
  crypto->init_hmac(key.slice(OpenVPNStaticKey::HMAC | out), key.slice(OpenVPNStaticKey::HMAC | in));
  crypto->init_cipher(key.slice(OpenVPNStaticKey::CIPHER | out), key.slice(OpenVPNStaticKey::CIPHER | in));
  const unsigned char op32[]{7, 0, 0, 23};
  const std::string payload = "a payload from the server";
  const auto packet = [&] {
    BufferAllocated buf(2048, BufAllocFlags::NO_FLAGS);
    buf.realign(128);
    buf.write(payload.data(), payload.size());
    crypto->encrypt(buf, op32);
    return buf;
  };

  BufferAllocated good = packet();
  Check(crypto->decrypt(good, 42, op32) == Error::SUCCESS && buf_to_string(good) == payload,
        "a valid epoch packet is not decrypted");
  BufferAllocated forged = packet();
  forged[0] = 0x7f;  // high byte of the epoch: no key for it
  Check(crypto->decrypt(forged, 42, op32) == Error::DECRYPT_ERROR && forged.empty(),
        "a packet of an unknown epoch is handed on (CVE-2026-126707)");
  for (const std::size_t size : {std::size_t{7}, PacketIDData::size(true) + 15}) {
    BufferAllocated cut = packet();
    cut.set_size(size);
    bool dropped = false;
    try {
      dropped = crypto->decrypt(cut, 42, op32) == Error::DECRYPT_ERROR && cut.empty();
    } catch (const std::exception&) {
    }
    Check(dropped, "a packet of " + std::to_string(size) + " bytes is not dropped (CVE-2026-126707)");
  }
  std::cout << "epoch packet without a 32 bit op (a crash here is CVE-2026-126709)" << std::endl;
  BufferAllocated v1 = packet();
  Check(crypto->decrypt(v1, 42, nullptr) == Error::DECRYPT_ERROR && v1.empty(), "a DATA_V1 epoch packet is handed on");
}

}  // namespace

int main(int argc, char** argv) {
  if (argc != 2) {
    std::cout << "usage: remote-cert-host <openvpn3-core/test/ssl/ directory>\n";
    return 2;
  }
  fixtures = argv[1];
  try {
    InitProcess::Init init;
    const unsigned long version = OpenSSL_version_num();
    std::cout << "host " << OpenSSL_version(OPENSSL_VERSION) << "\n";
    Check(version >= 0x30000000UL && version < 0x40000000UL, "host OpenSSL is not 3.x");
    CertificateChecks();
    Handshakes();
    EpochPackets();
  } catch (const std::exception& error) {
    Check(false, std::string("unexpected exception: ") + error.what());
  }
  if (failures != 0) {
    std::cout << failures << " of " << checks << " remote-cert checks FAILED\n";
    return 1;
  }
  std::cout << checks << " remote-cert checks passed against the pinned Core and host OpenSSL\n";
  return 0;
}
