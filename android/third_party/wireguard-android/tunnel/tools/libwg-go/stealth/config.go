/* SPDX-License-Identifier: Apache-2.0
 *
 * Configuration of the FuzeVPN stealth envelope: Xray-core carries the
 * datagrams of the local WireGuard device to the node's WireGuard endpoint,
 * through a VLESS + REALITY entry. Only the endpoint passed to wireguard-go
 * changes (127.0.0.1:<local port>); the WireGuard configuration does not.
 */

package stealth

import (
	"encoding/base64"
	"encoding/hex"
	"encoding/json/v2"
	"errors"
	"net/netip"
	"strings"

	"github.com/xtls/xray-core/app/dispatcher"
	"github.com/xtls/xray-core/app/proxyman"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/protocol"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/common/uuid"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/proxy/dokodemo"
	"github.com/xtls/xray-core/proxy/vless"
	vlessoutbound "github.com/xtls/xray-core/proxy/vless/outbound"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/reality"
	"github.com/xtls/xray-core/transport/internet/splithttp"
)

const (
	TransportRaw   = "vless-reality-raw"
	TransportXHTTP = "vless-reality-xhttp"

	// Tags of the only inbound and of the outbound that a switch replaces.
	inboundTag  = "wireguard-local"
	outboundTag = "entry"
)

var errInvalid = errors.New("invalid stealth configuration")

// defaultMaxConnections is both the XMUX default of infra/conf and the largest
// max_parallel_connections that the API may hand out.
const defaultMaxConnections = 3

// Server is one candidate: an entry and one of its transports.
type Server struct {
	Address    netip.Addr
	Port       uint16
	Transport  string
	UUID       string
	ServerName string
	PublicKey  []byte
	ShortID    string
	Path       string
	// MaxConnections caps the XMUX connections of an XHTTP transport (1 to 3).
	MaxConnections int32
}

// AddrPort is the only address the dialer controller lets Xray reach for this candidate.
func (s *Server) AddrPort() netip.AddrPort {
	return netip.AddrPortFrom(s.Address, s.Port)
}

// StartConfig is the argument of xrayStart.
type StartConfig struct {
	WireGuardPort uint16
	Destination   netip.AddrPort
	Server        *Server
}

type serverJSON struct {
	Address     string  `json:"address"`
	Port        int     `json:"port"`
	Transport   string  `json:"transport"`
	UUID        string  `json:"uuid"`
	ServerName  string  `json:"server_name"`
	PublicKey   string  `json:"public_key"`
	ShortID     *string `json:"short_id"`
	Fingerprint string  `json:"fingerprint"`
	Path        *string `json:"path"`
	Mode        *string `json:"mode"`
	// Optional policy of the entry (1 to 3, 3 when absent); XHTTP only uses it.
	MaxParallelConnections *int `json:"max_parallel_connections"`
}

type startJSON struct {
	WireGuardPort int         `json:"wireguard_port"`
	Destination   string      `json:"destination"`
	Server        *serverJSON `json:"server"`
}

// strictly decodes one JSON object: unknown, duplicate or differently cased
// members, invalid UTF-8 and trailing data are refused.
func decodeStrict(data []byte, value any) error {
	return json.Unmarshal(data, value, json.RejectUnknownMembers(true))
}

// DecodeStart decodes and validates the argument of xrayStart.
func DecodeStart(data []byte) (*StartConfig, error) {
	var raw startJSON
	if err := decodeStrict(data, &raw); err != nil || raw.Server == nil {
		return nil, errInvalid
	}
	if raw.WireGuardPort < 1 || raw.WireGuardPort > 65535 {
		return nil, errInvalid
	}
	destination, err := netip.ParseAddrPort(raw.Destination)
	if err != nil || !destination.Addr().Is4() || destination.Port() == 0 || destination.String() != raw.Destination {
		return nil, errInvalid
	}
	server, err := validateServer(raw.Server)
	if err != nil {
		return nil, err
	}
	return &StartConfig{WireGuardPort: uint16(raw.WireGuardPort), Destination: destination, Server: server}, nil
}

// DecodeServer decodes and validates the argument of xraySwitch.
func DecodeServer(data []byte) (*Server, error) {
	var raw serverJSON
	if err := decodeStrict(data, &raw); err != nil {
		return nil, errInvalid
	}
	return validateServer(&raw)
}

func validateServer(raw *serverJSON) (*Server, error) {
	// A literal address only: Xray must never resolve a name outside the tunnel.
	address, err := netip.ParseAddr(raw.Address)
	if err != nil || address.Zone() != "" || address.Is4In6() || address.String() != raw.Address ||
		address.IsUnspecified() || address.IsMulticast() || address.IsLinkLocalUnicast() {
		return nil, errInvalid
	}
	if raw.Port < 1 || raw.Port > 65535 {
		return nil, errInvalid
	}
	if raw.Fingerprint != "chrome" || !isHostName(raw.ServerName) || !isCanonicalUUID(raw.UUID) {
		return nil, errInvalid
	}
	publicKey, err := base64.RawURLEncoding.Strict().DecodeString(raw.PublicKey)
	if err != nil || len(raw.PublicKey) != 43 || len(publicKey) != 32 {
		return nil, errInvalid
	}
	shortID := ""
	if raw.ShortID != nil {
		shortID = *raw.ShortID
	}
	if len(shortID) > 16 || len(shortID)%2 != 0 || !isHex(shortID) {
		return nil, errInvalid
	}
	maxConnections := defaultMaxConnections
	if raw.MaxParallelConnections != nil {
		if *raw.MaxParallelConnections < 1 || *raw.MaxParallelConnections > defaultMaxConnections {
			return nil, errInvalid
		}
		maxConnections = *raw.MaxParallelConnections
	}
	server := &Server{
		Address:        address,
		Port:           uint16(raw.Port),
		Transport:      raw.Transport,
		UUID:           raw.UUID,
		ServerName:     raw.ServerName,
		PublicKey:      publicKey,
		ShortID:        shortID,
		MaxConnections: int32(maxConnections),
	}
	switch raw.Transport {
	case TransportRaw:
		if raw.Path != nil || raw.Mode != nil {
			return nil, errInvalid
		}
	case TransportXHTTP:
		if raw.Path == nil || !isPath(*raw.Path) || (raw.Mode != nil && *raw.Mode != "auto") {
			return nil, errInvalid
		}
		server.Path = *raw.Path
	default:
		return nil, errInvalid
	}
	return server, nil
}

func isHex(value string) bool {
	for _, c := range value {
		if !('0' <= c && c <= '9' || 'a' <= c && c <= 'f' || 'A' <= c && c <= 'F') {
			return false
		}
	}
	return true
}

func isCanonicalUUID(value string) bool {
	if len(value) != 36 || value == "00000000-0000-0000-0000-000000000000" {
		return false
	}
	for i, c := range value {
		switch i {
		case 8, 13, 18, 23:
			if c != '-' {
				return false
			}
		default:
			if !('0' <= c && c <= '9' || 'a' <= c && c <= 'f') {
				return false
			}
		}
	}
	return true
}

func isHostName(value string) bool {
	if len(value) == 0 || len(value) > 253 {
		return false
	}
	if _, err := netip.ParseAddr(value); err == nil {
		return false
	}
	for _, label := range strings.Split(value, ".") {
		if len(label) == 0 || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for _, c := range label {
			if !('0' <= c && c <= '9' || 'a' <= c && c <= 'z' || 'A' <= c && c <= 'Z' || c == '-') {
				return false
			}
		}
	}
	return true
}

func isPath(value string) bool {
	if len(value) == 0 || len(value) > 256 || value[0] != '/' {
		return false
	}
	for _, c := range value {
		if c <= ' ' || c >= 0x7f || c == '?' || c == '#' || c == '%' || c == '\\' {
			return false
		}
	}
	return true
}

// realityConfig is what infra/conf builds for a REALITY client: without
// SpiderY, a refused authentication makes the client index an empty slice.
func realityConfig(server *Server) *reality.Config {
	shortID := make([]byte, 8)
	hex.Decode(shortID, []byte(server.ShortID))
	return &reality.Config{
		Fingerprint: "chrome",
		ServerName:  server.ServerName,
		PublicKey:   server.PublicKey,
		ShortId:     shortID,
		SpiderX:     "/",
		SpiderY:     make([]int64, 10),
	}
}

// splitHTTPConfig is what infra/conf builds for {"path", "mode": "auto"},
// including its default XMUX (connections rotated), except that the number of
// connections is the entry's max_parallel_connections (infra/conf's 3 by default).
func splitHTTPConfig(server *Server) *splithttp.Config {
	return &splithttp.Config{
		Path:                 server.Path,
		Mode:                 "auto",
		XPaddingBytes:        &splithttp.RangeConfig{},
		XPaddingKey:          "x_padding",
		XPaddingHeader:       "X-Padding",
		XPaddingPlacement:    "queryInHeader",
		XPaddingMethod:       "repeat-x",
		UplinkHTTPMethod:     "POST",
		SessionIDPlacement:   "path",
		SeqPlacement:         "path",
		UplinkDataPlacement:  splithttp.PlacementAuto,
		UplinkDataKey:        "X-Data",
		UplinkChunkSize:      &splithttp.RangeConfig{},
		ScMaxEachPostBytes:   &splithttp.RangeConfig{},
		ScMinPostsIntervalMs: &splithttp.RangeConfig{},
		ScStreamUpServerSecs: &splithttp.RangeConfig{},
		SessionIDLength:      &splithttp.RangeConfig{},
		Xmux: &splithttp.XmuxConfig{
			MaxConcurrency:   &splithttp.RangeConfig{},
			MaxConnections:   &splithttp.RangeConfig{From: server.MaxConnections, To: server.MaxConnections},
			CMaxReuseTimes:   &splithttp.RangeConfig{},
			HMaxRequestTimes: &splithttp.RangeConfig{From: 600, To: 900},
			HMaxReusableSecs: &splithttp.RangeConfig{From: 1800, To: 3000},
		},
	}
}

// OutboundConfig is the VLESS outbound towards server: no flow, no Mux; the
// UDP of WireGuard travels as XUDP, as with an ordinary Xray client.
func OutboundConfig(server *Server) *core.OutboundHandlerConfig {
	security := serial.ToTypedMessage(realityConfig(server))
	stream := &internet.StreamConfig{
		ProtocolName:     "tcp",
		SecurityType:     security.Type,
		SecuritySettings: []*serial.TypedMessage{security},
	}
	if server.Transport == TransportXHTTP {
		stream.ProtocolName = "splithttp"
		stream.TransportSettings = []*internet.TransportConfig{{
			ProtocolName: "splithttp",
			Settings:     serial.ToTypedMessage(splitHTTPConfig(server)),
		}}
	}
	id := uuid.UUID{}
	if parsed, err := uuid.ParseString(server.UUID); err == nil {
		id = parsed
	}
	return &core.OutboundHandlerConfig{
		Tag: outboundTag,
		SenderSettings: serial.ToTypedMessage(&proxyman.SenderConfig{
			StreamSettings: stream,
			TargetStrategy: internet.DomainStrategy_AS_IS,
		}),
		ProxySettings: serial.ToTypedMessage(&vlessoutbound.Config{
			Vnext: &protocol.ServerEndpoint{
				Address: xnet.NewIPOrDomain(xnet.ParseAddress(server.Address.String())),
				Port:    uint32(server.Port),
				User: &protocol.User{
					Account: serial.ToTypedMessage(&vless.Account{Id: id.String(), Encryption: "none"}),
				},
			},
		}),
	}
}

// InstanceConfig is the whole Xray configuration: a UDP `tunnel` (dokodemo)
// inbound on 127.0.0.1:localPort, rewritten to the node's WireGuard endpoint,
// and the VLESS outbound. No log app: the process-wide handler is ours.
func InstanceConfig(config *StartConfig, localPort uint16) *core.Config {
	return &core.Config{
		App: []*serial.TypedMessage{
			serial.ToTypedMessage(&dispatcher.Config{}),
			serial.ToTypedMessage(&proxyman.OutboundConfig{}),
			serial.ToTypedMessage(&proxyman.InboundConfig{}),
		},
		Inbound: []*core.InboundHandlerConfig{{
			Tag: inboundTag,
			ReceiverSettings: serial.ToTypedMessage(&proxyman.ReceiverConfig{
				PortList: &xnet.PortList{Range: []*xnet.PortRange{xnet.SinglePortRange(xnet.Port(localPort))}},
				Listen:   xnet.NewIPOrDomain(xnet.ParseAddress("127.0.0.1")),
			}),
			ProxySettings: serial.ToTypedMessage(&dokodemo.Config{
				AllowedNetworks: []xnet.Network{xnet.Network_UDP},
				RewriteAddress:  xnet.NewIPOrDomain(xnet.ParseAddress(config.Destination.Addr().String())),
				RewritePort:     uint32(config.Destination.Port()),
			}),
		}},
		Outbound: []*core.OutboundHandlerConfig{OutboundConfig(config.Server)},
	}
}
