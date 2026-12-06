//go:build stealth_infraconf

/* SPDX-License-Identifier: Apache-2.0 */

// The reference of InstanceConfig is infra/conf, which needs modules that
// libwg-go's go.sum does not pin (they are not linked into libwg-go.so): run
// with -tags stealth_infraconf and a module cache that holds them.

package stealth

import (
	"encoding/json"
	"fmt"
	"strings"
	"testing"

	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/infra/conf"
	"google.golang.org/protobuf/encoding/prototext"
	"google.golang.org/protobuf/proto"
)

// labClient is the client configuration of the LAB bench (form 1, "dokodemo"),
// as infra/conf reads it: the reference of InstanceConfig.
func labClient(localPort uint16, destination string, address string, port int, transport, shortID, path string) string {
	host, rewritePort, _ := strings.Cut(destination, ":")
	stream := map[string]any{
		"network":  "raw",
		"security": "reality",
		"realitySettings": map[string]any{
			"serverName": "www.exemple.test", "fingerprint": "chrome", "password": testPublicKey, "shortId": shortID,
		},
	}
	if transport == TransportXHTTP {
		stream["network"] = "xhttp"
		stream["xhttpSettings"] = map[string]any{"path": path, "mode": "auto"}
	}
	config := map[string]any{
		"inbounds": []any{map[string]any{
			"tag": "wireguard-local", "listen": "127.0.0.1", "port": localPort, "protocol": "tunnel",
			"settings": map[string]any{"allowedNetwork": "udp", "rewriteAddress": host, "rewritePort": json.Number(rewritePort)},
		}},
		"outbounds": []any{map[string]any{
			"tag": "entry", "protocol": "vless",
			"settings":       map[string]any{"address": address, "port": port, "id": testUUID, "encryption": "none"},
			"streamSettings": stream,
		}},
	}
	data, _ := json.Marshal(config)
	return string(data)
}

func describe(t *testing.T, message proto.Message) string {
	t.Helper()
	text := prototext.Format(message)
	if typed, ok := message.(*serial.TypedMessage); ok {
		if instance, err := typed.GetInstance(); err == nil {
			text += "\n" + prototext.Format(instance.(proto.Message))
		}
	}
	return text
}

func TestInstanceConfigIsWhatInfraConfBuildsForTheLabClient(t *testing.T) {
	cases := []struct {
		address, transport, shortID, path string
		port                              int
	}{
		{"198.51.100.24", TransportRaw, "", "", 443},
		{"198.51.100.24", TransportRaw, "0123456789abcdef", "", 443},
		{"2001:db8::24", TransportRaw, "a1b2", "", 8443},
		{"198.51.100.24", TransportXHTTP, "0123456789abcdef", "/lab", 443},
		{"2001:db8::24", TransportXHTTP, "ab", "/x/y-z_1", 8443},
	}
	for _, c := range cases {
		t.Run(c.transport+"-"+c.address+"-"+c.shortID, func(t *testing.T) {
			extra := ""
			if c.transport == TransportXHTTP {
				extra = fmt.Sprintf(`,"path":%q,"mode":"auto"`, c.path)
			}
			config, err := DecodeStart([]byte(startJSONText(serverJSONText(c.address, c.port, c.transport, c.shortID, extra))))
			if err != nil {
				t.Fatal(err)
			}
			got := InstanceConfig(config, 41234)

			var reference conf.Config
			if err := json.Unmarshal([]byte(labClient(41234, "203.0.113.10:51820", c.address, c.port, c.transport, c.shortID, c.path)), &reference); err != nil {
				t.Fatal(err)
			}
			want, err := reference.Build()
			if err != nil {
				t.Fatal(err)
			}
			// infra/conf puts its log app first; the glue installs its own log handler instead.
			if len(want.App) == 0 || want.App[0].Type != "xray.app.log.Config" {
				t.Fatalf("unexpected first app: %v", want.App)
			}
			want.App = want.App[1:]
			if !proto.Equal(want, got) {
				for i := range max(len(want.App), len(got.App)) {
					if i >= len(want.App) || i >= len(got.App) || !proto.Equal(want.App[i], got.App[i]) {
						t.Errorf("app %d differs", i)
					}
				}
				if !proto.Equal(want.Inbound[0], got.Inbound[0]) {
					t.Errorf("inbound differs:\nwant %s\ngot %s", describe(t, want.Inbound[0].ReceiverSettings)+describe(t, want.Inbound[0].ProxySettings),
						describe(t, got.Inbound[0].ReceiverSettings)+describe(t, got.Inbound[0].ProxySettings))
				}
				if !proto.Equal(want.Outbound[0], got.Outbound[0]) {
					t.Errorf("outbound differs:\nwant %s\ngot %s", describe(t, want.Outbound[0].SenderSettings)+describe(t, want.Outbound[0].ProxySettings),
						describe(t, got.Outbound[0].SenderSettings)+describe(t, got.Outbound[0].ProxySettings))
				}
				t.Fatal("configuration differs from infra/conf")
			}
		})
	}
}
