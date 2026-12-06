/* SPDX-License-Identifier: Apache-2.0 */

package stealth

// The comparison with infra/conf is in infraconf_test.go, behind the
// stealth_infraconf build tag: infra/conf needs modules that libwg-go's go.sum
// does not pin. Every other test runs offline from the source distribution.

import (
	"fmt"
	"strings"
	"testing"
)

const (
	testUUID      = "66ad4540-b58c-4ad2-9926-ea63445a9b57"
	testPublicKey = "Z84J2IelR9ch3k8VtlVhhs5ycBUlXA7wHBWcBrjqnAw"
)

func serverJSONText(address string, port int, transport, shortID string, extra string) string {
	return fmt.Sprintf(`{"address":%q,"port":%d,"transport":%q,"uuid":%q,"server_name":"www.exemple.test",`+
		`"public_key":%q,"short_id":%q,"fingerprint":"chrome"%s}`, address, port, transport, testUUID, testPublicKey, shortID, extra)
}

func startJSONText(server string) string {
	return `{"wireguard_port":51001,"destination":"203.0.113.10:51820","server":` + server + `}`
}

func TestStrictDecoding(t *testing.T) {
	raw := serverJSONText("198.51.100.24", 443, TransportRaw, "0123", "")
	xhttp := serverJSONText("198.51.100.24", 443, TransportXHTTP, "0123", `,"path":"/p","mode":"auto"`)
	for _, valid := range []string{
		startJSONText(raw),
		startJSONText(xhttp),
		startJSONText(serverJSONText("2001:db8::24", 65535, TransportRaw, "", "")),
		startJSONText(serverJSONText("198.51.100.24", 1, TransportXHTTP, "0123456789ABCDEF", `,"path":"/p"`)),
		startJSONText(strings.Replace(raw, `,"short_id":"0123"`, "", 1)),
	} {
		if _, err := DecodeStart([]byte(valid)); err != nil {
			t.Errorf("refused %s: %v", valid, err)
		}
	}
	invalid := map[string]string{
		"unknown member":          strings.Replace(startJSONText(raw), `"wireguard_port"`, `"extra":1,"wireguard_port"`, 1),
		"unknown server member":   startJSONText(strings.Replace(raw, `"port"`, `"flow":"xtls-rprx-vision","port"`, 1)),
		"duplicate member":        strings.Replace(startJSONText(raw), `"wireguard_port":51001`, `"wireguard_port":51001,"wireguard_port":51002`, 1),
		"duplicate server":        startJSONText(strings.Replace(raw, `"port":443`, `"port":443,"port":444`, 1)),
		"case":                    strings.Replace(startJSONText(raw), `"wireguard_port"`, `"WireGuard_Port"`, 1),
		"trailing data":           startJSONText(raw) + `{}`,
		"not an object":           `[]`,
		"no server":               `{"wireguard_port":51001,"destination":"203.0.113.10:51820"}`,
		"null server":             `{"wireguard_port":51001,"destination":"203.0.113.10:51820","server":null}`,
		"invalid UTF-8":           strings.Replace(startJSONText(raw), "www.exemple.test", "www.exemple\xff.test", 1),
		"wireguard port 0":        strings.Replace(startJSONText(raw), "51001", "0", 1),
		"wireguard port 65536":    strings.Replace(startJSONText(raw), "51001", "65536", 1),
		"wireguard port string":   strings.Replace(startJSONText(raw), "51001", `"51001"`, 1),
		"destination name":        strings.Replace(startJSONText(raw), "203.0.113.10:51820", "node.example:51820", 1),
		"destination IPv6":        strings.Replace(startJSONText(raw), "203.0.113.10:51820", "[2001:db8::1]:51820", 1),
		"destination no port":     strings.Replace(startJSONText(raw), "203.0.113.10:51820", "203.0.113.10", 1),
		"destination port 0":      strings.Replace(startJSONText(raw), "203.0.113.10:51820", "203.0.113.10:0", 1),
		"destination leading 0":   strings.Replace(startJSONText(raw), "203.0.113.10:51820", "203.0.113.010:51820", 1),
		"address name":            startJSONText(strings.Replace(raw, "198.51.100.24", "entry.example", 1)),
		"address zone":            startJSONText(strings.Replace(raw, "198.51.100.24", "fe80::1%wlan0", 1)),
		"address mapped":          startJSONText(strings.Replace(raw, "198.51.100.24", "::ffff:198.51.100.24", 1)),
		"address unspecified":     startJSONText(strings.Replace(raw, "198.51.100.24", "0.0.0.0", 1)),
		"address not canonical":   startJSONText(strings.Replace(raw, "198.51.100.24", "2001:DB8::24", 1)),
		"port 0":                  startJSONText(strings.Replace(raw, `"port":443`, `"port":0`, 1)),
		"port 65536":              startJSONText(strings.Replace(raw, `"port":443`, `"port":65536`, 1)),
		"uuid upper case":         startJSONText(strings.Replace(raw, testUUID, strings.ToUpper(testUUID), 1)),
		"uuid nil":                startJSONText(strings.Replace(raw, testUUID, "00000000-0000-0000-0000-000000000000", 1)),
		"uuid without dashes":     startJSONText(strings.Replace(raw, testUUID, strings.ReplaceAll(testUUID, "-", ""), 1)),
		"public key padded":       startJSONText(strings.Replace(raw, testPublicKey, testPublicKey+"=", 1)),
		"public key short":        startJSONText(strings.Replace(raw, testPublicKey, testPublicKey[:42], 1)),
		"public key base64":       startJSONText(strings.Replace(raw, testPublicKey, strings.Replace(testPublicKey, "Z", "/", 1), 1)),
		"short id odd":            startJSONText(strings.Replace(raw, `"0123"`, `"012"`, 1)),
		"short id long":           startJSONText(strings.Replace(raw, `"0123"`, `"0123456789abcdef01"`, 1)),
		"short id not hex":        startJSONText(strings.Replace(raw, `"0123"`, `"01zz"`, 1)),
		"fingerprint":             startJSONText(strings.Replace(raw, `"chrome"`, `"firefox"`, 1)),
		"server name empty":       startJSONText(strings.Replace(raw, "www.exemple.test", "", 1)),
		"server name address":     startJSONText(strings.Replace(raw, "www.exemple.test", "192.0.2.1", 1)),
		"server name invalid":     startJSONText(strings.Replace(raw, "www.exemple.test", "www..exemple.test", 1)),
		"transport unknown":       startJSONText(strings.Replace(raw, TransportRaw, "vless-reality-grpc", 1)),
		"raw with path":           startJSONText(strings.Replace(raw, `"fingerprint"`, `"path":"/p","fingerprint"`, 1)),
		"raw with mode":           startJSONText(strings.Replace(raw, `"fingerprint"`, `"mode":"auto","fingerprint"`, 1)),
		"xhttp without path":      startJSONText(strings.Replace(xhttp, `"path":"/p",`, "", 1)),
		"xhttp relative path":     startJSONText(strings.Replace(xhttp, `"path":"/p"`, `"path":"p"`, 1)),
		"xhttp path with query":   startJSONText(strings.Replace(xhttp, `"path":"/p"`, `"path":"/p?ed=2048"`, 1)),
		"xhttp other mode":        startJSONText(strings.Replace(xhttp, `"mode":"auto"`, `"mode":"packet-up"`, 1)),
		"xhttp mode upper case":   startJSONText(strings.Replace(xhttp, `"mode":"auto"`, `"mode":"AUTO"`, 1)),
		"public key not a string": startJSONText(strings.Replace(raw, `"`+testPublicKey+`"`, "42", 1)),
	}
	for name, data := range invalid {
		if _, err := DecodeStart([]byte(data)); err == nil {
			t.Errorf("%s: accepted %s", name, data)
		}
	}
	if _, err := DecodeServer([]byte(xhttp)); err != nil {
		t.Errorf("switch refused %s: %v", xhttp, err)
	}
	for _, data := range []string{raw + " x", `{"address":"198.51.100.24"}`, strings.Replace(raw, `"uuid"`, `"UUID"`, 1)} {
		if _, err := DecodeServer([]byte(data)); err == nil {
			t.Errorf("switch accepted %s", data)
		}
	}
}

// max_parallel_connections is the entry's policy: it sets XMUX MaxConnections
// of an XHTTP transport (1 to 3, infra/conf's 3 when absent).
func TestMaxParallelConnectionsCapsXMUX(t *testing.T) {
	xhttp := serverJSONText("198.51.100.24", 443, TransportXHTTP, "0123", `,"path":"/p","mode":"auto"`)
	raw := serverJSONText("198.51.100.24", 443, TransportRaw, "0123", "")
	withPolicy := func(server, value string) string {
		return strings.Replace(server, `"fingerprint"`, `"max_parallel_connections":`+value+`,"fingerprint"`, 1)
	}
	for _, c := range []struct {
		server string
		want   int32
	}{
		{xhttp, 3},
		{withPolicy(xhttp, "null"), 3},
		{withPolicy(xhttp, "1"), 1},
		{withPolicy(xhttp, "2"), 2},
		{withPolicy(xhttp, "3"), 3},
	} {
		config, err := DecodeStart([]byte(startJSONText(c.server)))
		if err != nil {
			t.Errorf("refused %s: %v", c.server, err)
			continue
		}
		switched, err := DecodeServer([]byte(c.server))
		if err != nil {
			t.Errorf("switch refused %s: %v", c.server, err)
			continue
		}
		for _, server := range []*Server{config.Server, switched} {
			got := splitHTTPConfig(server).Xmux.MaxConnections
			if got.From != c.want || got.To != c.want {
				t.Errorf("%s: XMUX MaxConnections %d-%d, want %d", c.server, got.From, got.To, c.want)
			}
		}
	}
	if _, err := DecodeStart([]byte(startJSONText(withPolicy(raw, "1")))); err != nil {
		t.Errorf("raw refused the policy: %v", err)
	}
	for _, value := range []string{"0", "4", "-1", "16", "2.5", "3.0", "1e0", `"3"`, "true", "[]", "{}"} {
		for _, server := range []string{withPolicy(xhttp, value), withPolicy(raw, value)} {
			if _, err := DecodeStart([]byte(startJSONText(server))); err == nil {
				t.Errorf("accepted %s", server)
			}
			if _, err := DecodeServer([]byte(server)); err == nil {
				t.Errorf("switch accepted %s", server)
			}
		}
	}
	duplicate := strings.Replace(withPolicy(xhttp, "1"), `"fingerprint"`, `"max_parallel_connections":3,"fingerprint"`, 1)
	if _, err := DecodeServer([]byte(duplicate)); err == nil {
		t.Errorf("switch accepted %s", duplicate)
	}
}
