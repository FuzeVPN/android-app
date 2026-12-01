// SPDX-License-Identifier: MPL-2.0
#pragma once

#include <optional>
#include <string>
#include <string_view>
#include <vector>

namespace fuzevpn::openvpn {

// TLS settings the adapter gives Core with every validated profile. TLS 1.2
// at least; 1.3 is used whenever the server offers it. The "preferred"
// certificate profile is OpenSSL security level 2: certificate, signature and
// key-exchange strength of 112 bits or more (RSA, DSA and DH keys of 2048
// bits, EC keys of 224 bits, no SHA-1 signature) and no TLS 1.2 cipher suite
// with a SHA-1 MAC.
inline constexpr std::string_view kCoreTlsVersionMin = "tls_1_2";
inline constexpr std::string_view kCoreTlsCertProfile = "preferred";

// Directives appended to a validated profile before Core reads it: a pushed
// data cipher is accepted only from the validated list. Core's pull-filter
// rejects any other, "none" included, which ends the session (CLIENT_RESTART)
// before the data channel starts.
// The names come from the validator. An empty list, or a name with anything
// but A-Z, 0-9 and '-', is refused here as well (nullopt): no value can add a
// directive or leave the data channel unconstrained.
// The server certificate's key usage and extended key usage are checked by the
// profile's own "remote-cert-tls server", which the pinned Core applies since
// the CVE-2026-106017 backport (patches/openvpn3). No directive is added for
// them: an explicit remote-cert-ku or remote-cert-eku would replace that half.
inline std::optional<std::string> CoreDirectives(const std::vector<std::string>& data_ciphers) {
  if (data_ciphers.empty()) return std::nullopt;
  std::string directives;
  for (const std::string& cipher : data_ciphers) {
    if (cipher.empty() || cipher.size() > 32) return std::nullopt;
    for (const char character : cipher) {
      const bool allowed = (character >= 'A' && character <= 'Z') ||
                           (character >= '0' && character <= '9') || character == '-';
      if (!allowed) return std::nullopt;
    }
    directives += "pull-filter accept \"cipher " + cipher + "\"\n";
  }
  return directives + "pull-filter reject cipher\n";
}

}  // namespace fuzevpn::openvpn
