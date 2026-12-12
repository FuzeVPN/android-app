// SPDX-License-Identifier: Apache-2.0
package main

import (
	"bytes"
	"crypto/ecdh"
	"crypto/rand"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun/tuntest"
)

func amneziaTestConfig(t *testing.T, headerKey [32]byte) (settings, publicKey string) {
	t.Helper()
	key, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal("generating test key")
	}
	settings = fmt.Sprintf("private_key=%x\nlisten_port=0\n"+
		"s1=16\ns2=16\ns3=16\ns4=16\nh1=1\nh2=2\nh3=3\nh4=4\n"+
		"header_protection_key=%x\nrandom_trailers=1\ndisable_cookies=0\n", key.Bytes(), headerKey)
	return settings, fmt.Sprintf("%x", key.PublicKey().Bytes())
}

func amneziaTestSockets(t *testing.T, sockets conn.PeekLookAtSocketFd) [2]int {
	t.Helper()
	v4, err4 := sockets.PeekLookAtSocketFd4()
	v6, err6 := sockets.PeekLookAtSocketFd6()
	if err4 != nil || err6 != nil || v4 < 0 || v6 < 0 || v4 == v6 {
		t.Fatal("expected distinct IPv4 and IPv6 sockets")
	}
	return [2]int{v4, v6}
}

// Only the test reads the internal UAPI to find the ephemeral port. Never
// print the response or the supplied configuration, even on failure.
func amneziaTestPort(t *testing.T, d *amneziaDevice) string {
	t.Helper()
	raw, err := d.dev.IpcGet()
	if err != nil {
		t.Fatal("reading local port")
	}
	for line := range strings.Lines(raw) {
		if port, ok := strings.CutPrefix(strings.TrimSpace(line), "listen_port="); ok {
			if n, err := strconv.ParseUint(port, 10, 16); err == nil && n != 0 {
				return port
			}
		}
	}
	t.Fatal("missing local port")
	return ""
}

func checkAmneziaTestStats(t *testing.T, d *amneziaDevice, publicKey string) {
	t.Helper()
	stats, err := d.IpcGet()
	if err != nil {
		t.Fatal("reading tunnel statistics")
	}
	fields := make(map[string]string)
	for line := range strings.Lines(stats) {
		key, value, ok := strings.Cut(strings.TrimSuffix(line, "\n"), "=")
		if _, seen := fields[key]; !ok || seen {
			t.Fatal("malformed or duplicate statistics")
		}
		fields[key] = value
	}
	if len(fields) != 5 || fields["public_key"] != publicKey {
		t.Fatal("unexpected statistics fields or public key")
	}
	for _, k := range []string{"rx_bytes", "tx_bytes", "last_handshake_time_sec", "last_handshake_time_nsec"} {
		v, err := strconv.ParseUint(fields[k], 10, 64)
		if err != nil || (k != "last_handshake_time_nsec" && v == 0) {
			t.Fatalf("invalid statistic %s", k)
		}
	}
}

func TestAmneziaStartupFailure(t *testing.T) {
	var headerKey [32]byte
	rand.Read(headerKey[:])
	settings, pub := amneziaTestConfig(t, headerKey)
	for _, bad := range []string{
		settings + "replace_peers=true\npublic_key=" + pub + "\n",
		strings.Replace(settings, "listen_port=0", "listen_port=65536", 1),
		strings.Replace(settings, "s4=16", "s4=0", 1),
		strings.Replace(settings, "random_trailers=1", "random_trailers=0", 1),
		strings.Replace(settings, fmt.Sprintf("%x", headerKey), strings.Repeat("0", 64), 1),
	} {
		tun := tuntest.NewChannelTUN().TUN()
		<-tun.Events() // Explicit Up, as with an Android TUN.
		if d := startAmnezia(tun, bad); d != nil {
			d.Close()
			t.Fatal("invalid interface accepted")
		}
		select {
		case _, ok := <-tun.Events():
			if ok {
				t.Fatal("TUN still active after failed startup")
			}
		default:
			t.Fatal("TUN was not closed on failed startup")
		}
	}
}

func TestAmneziaProtectedLoopback(t *testing.T) {
	var headerKey [32]byte
	rand.Read(headerKey[:])
	var pair [2]struct {
		tun             *tuntest.ChannelTUN
		d               *amneziaDevice
		ip              netip.Addr
		port, publicKey string
		fds             [2]int
	}
	for i := range pair {
		p := &pair[i]
		settings, publicKey := amneziaTestConfig(t, headerKey)
		p.publicKey = publicKey
		p.ip = netip.AddrFrom4([4]byte{10, 240, 0, byte(i + 1)})
		p.tun = tuntest.NewChannelTUN()
		<-p.tun.TUN().Events() // Drain the simulated EventUp before explicit startup.
		p.d = startAmnezia(p.tun.TUN(), settings)
		if p.d == nil {
			t.Fatalf("starting interface %d", i)
		}
		t.Cleanup(p.d.Close)
		p.port = amneziaTestPort(t, p.d)
		p.fds = amneziaTestSockets(t, p.d.sockets)
		if stats, err := p.d.IpcGet(); err != nil || stats != "" {
			t.Fatal("unexpected output before peer activation")
		}
	}
	for i := range pair {
		p, remote := &pair[i], &pair[1-i]
		addr := "127.0.0.1:" + remote.port
		ep, err := p.d.bind.ParseEndpoint(addr)
		if err != nil {
			t.Fatal("parsing loopback address")
		}
		peer := fmt.Sprintf("replace_peers=true\npublic_key=%s\nallowed_ip=%s/32\nendpoint=%s\n",
			remote.publicKey, remote.ip, addr)
		if i == 1 {
			peer += "persistent_keepalive_interval=25\n"
		}
		if p.d.IpcSet(peer+"listen_port=0\n") == nil {
			t.Fatal("peer configuration accepted an interface setting")
		}
		if !errors.Is(p.d.bind.Send([][]byte{{0}}, ep), net.ErrClosed) {
			t.Fatal("UDP send allowed before socket protection")
		}
		if p.d.IpcSet(peer) != nil || p.d.IpcSet(peer) == nil {
			t.Fatal("expected one successful peer activation")
		}
	}
	// No retry: the first packet must use the configured transport padding.
	for _, i := range []int{1, 0} {
		p, remote := &pair[i], &pair[1-i]
		packet := tuntest.Ping(remote.ip, p.ip)
		deadline := time.After(8 * time.Second)
		select {
		case p.tun.Outbound <- packet:
		case <-deadline:
			t.Fatalf("TUN %d did not read", i)
		}
		select {
		case got := <-remote.tun.Inbound:
			if !bytes.Equal(packet, got) {
				t.Fatal("inner packet changed")
			}
		case <-deadline:
			t.Fatalf("no packet received from peer %d", i)
		}
	}
	for i := range pair {
		p := &pair[i]
		checkAmneziaTestStats(t, p.d, pair[1-i].publicKey)
		if amneziaTestSockets(t, p.d.sockets) != p.fds {
			t.Fatal("protected descriptors changed during activation")
		}
		if !errors.Is(p.d.dev.BindUpdate(), conn.ErrBindAlreadyOpen) {
			t.Fatal("expected rebind to fail")
		}
	}
}
