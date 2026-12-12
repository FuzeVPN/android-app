/* SPDX-License-Identifier: Apache-2.0
 *
 * Copyright © 2017-2022 Jason A. Donenfeld <Jason@zx2c4.com>. All Rights Reserved.
 * FuzeVPN adaptation of amneziawg-android/tunnel v3.1.20260814.
 */

package main

import (
	"bytes"
	"errors"
	"net"
	"strings"
	"sync"
	"sync/atomic"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
)

// VpnService.protect applies to a particular socket. A reopened bind would
// bypass it. A new tunnel (and new protection) is required for any rebind.
type amneziaBind struct {
	conn.Bind
	opened    atomic.Bool
	protected atomic.Bool
}

func (b *amneziaBind) Open(port uint16) ([]conn.ReceiveFunc, uint16, error) {
	if !b.opened.CompareAndSwap(false, true) {
		return nil, 0, conn.ErrBindAlreadyOpen
	}
	return b.Bind.Open(port)
}

func (b *amneziaBind) Send(bufs [][]byte, ep conn.Endpoint) error {
	// Withholding peers is insufficient on its own for cookie responses.
	if !b.protected.Load() {
		return net.ErrClosed
	}
	return b.Bind.Send(bufs, ep)
}

// NewDevice starts its TUN reader before IpcSet. That reader calculates its
// buffer offset *before* Read, possibly with the default S4=0. Hold the
// first read until peers are installed and return an empty batch so the
// reader recalculates the offset with S4=16 before consuming any packet.
type amneziaTun struct {
	tun.Device
	ready   <-chan struct{}
	release func()
}

func (t *amneziaTun) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	if t.ready != nil { // only RoutineReadFromTUN accesses this field
		<-t.ready
		t.ready = nil
		return 0, nil
	}
	return t.Device.Read(bufs, sizes, offset)
}

func (t *amneziaTun) Close() error {
	t.release() // also unblock the reader if startup or protection failed
	return t.Device.Close()
}

type amneziaDevice struct {
	dev     *device.Device
	bind    *amneziaBind
	tun     *amneziaTun
	sockets conn.PeekLookAtSocketFd
}

// Only the interface produced by Interface.toWgUserspaceString followed by
// the v3.1 fields is valid here. Reject incomplete profiles and early peers.
func validAmneziaInterface(settings string) bool {
	line, rest, _ := strings.Cut(settings, "\n")
	privateKey, ok := strings.CutPrefix(line, "private_key=")
	if !ok || !validAmneziaKey(privateKey) {
		return false
	}
	if strings.HasPrefix(rest, "listen_port=") {
		_, rest, _ = strings.Cut(rest, "\n")
	}
	const prefix = "s1=16\ns2=16\ns3=16\ns4=16\nh1=1\nh2=2\nh3=3\nh4=4\nheader_protection_key="
	const suffix = "\nrandom_trailers=1\ndisable_cookies=0\n"
	rest, ok = strings.CutPrefix(rest, prefix)
	if !ok {
		return false
	}
	headerKey, ok := strings.CutSuffix(rest, suffix)
	return ok && validAmneziaKey(headerKey)
}

func validAmneziaKey(key string) bool {
	if len(key) != 64 {
		return false
	}
	nonzero := false
	for _, c := range key {
		if !(c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F') {
			return false
		}
		nonzero = nonzero || c != '0'
	}
	return nonzero
}

// The caller transfers ownership of t even if startup fails. Configuration
// stays in process, with no external UAPI listener or engine logging.
func startAmnezia(t tun.Device, settings string) *amneziaDevice {
	udp := conn.NewStdNetBind()
	sockets, ok := udp.(conn.PeekLookAtSocketFd)
	if !ok || !validAmneziaInterface(settings) {
		t.Close()
		return nil
	}
	bind := &amneziaBind{Bind: udp}
	ready := make(chan struct{})
	gated := &amneziaTun{Device: t, ready: ready, release: sync.OnceFunc(func() { close(ready) })}
	dev := device.NewDevice(gated, bind, device.NewLogger(device.LogLevelSilent, ""))
	dev.DisableSomeRoamingForBrokenMobileSemantics()
	if dev.IpcSet(settings) != nil || dev.Up() != nil {
		dev.Close()
		return nil
	}
	return &amneziaDevice{dev: dev, bind: bind, tun: gated, sockets: sockets}
}

func (d *amneziaDevice) Close() {
	d.bind.protected.Store(false)
	d.dev.Close()
}

// Accept exactly one Peer.toWgUserspaceString from the protected Java path.
// The engine validates the endpoint, allowed IPs and keepalive values.
func validAmneziaPeer(settings string) bool {
	rest, ok := strings.CutPrefix(settings, "replace_peers=true\npublic_key=")
	publicKey, rest, _ := strings.Cut(rest, "\n")
	if !ok || !validAmneziaKey(publicKey) || !strings.HasPrefix(rest, "allowed_ip=") {
		return false
	}
	for strings.HasPrefix(rest, "allowed_ip=") {
		_, rest, _ = strings.Cut(rest, "\n")
	}
	if !strings.HasPrefix(rest, "endpoint=") {
		return false
	}
	_, rest, _ = strings.Cut(rest, "\n")
	if strings.HasPrefix(rest, "persistent_keepalive_interval=") {
		_, rest, _ = strings.Cut(rest, "\n")
	}
	return rest == ""
}

func (d *amneziaDevice) IpcSet(settings string) error {
	// GoBackend invokes this only after VpnService.protect has succeeded.
	// The initial keepalive may be sent synchronously inside IpcSet.
	if !validAmneziaPeer(settings) || !d.bind.protected.CompareAndSwap(false, true) {
		return errors.New("invalid AmneziaWG peer activation")
	}
	if err := d.dev.IpcSet(settings); err != nil {
		d.bind.protected.Store(false)
		return err
	}
	d.tun.release()
	return nil
}

// The pinned engine writes its entire UAPI response in one call. Copy only
// statistics to the result, keeping private and header keys out of JNI.
type amneziaStats struct{ strings.Builder }

func (s *amneziaStats) Write(data []byte) (int, error) {
	for line := range bytes.Lines(data) {
		key, _, _ := bytes.Cut(line, []byte("="))
		switch string(key) {
		case "public_key", "rx_bytes", "tx_bytes", "last_handshake_time_sec", "last_handshake_time_nsec":
			s.Builder.Write(line)
		}
	}
	return len(data), nil
}

func (d *amneziaDevice) IpcGet() (string, error) {
	var stats amneziaStats
	if err := d.dev.IpcGetOperation(&stats); err != nil {
		return "", err
	}
	return stats.String(), nil
}
