/* SPDX-License-Identifier: Apache-2.0 */

package stealth

import (
	"bytes"
	"context"
	"crypto/ecdh"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"log"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
	"unsafe"

	"github.com/xtls/xray-core/common"
	"github.com/xtls/xray-core/common/buf"
	xlog "github.com/xtls/xray-core/common/log"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/features/inbound"
	"github.com/xtls/xray-core/features/outbound"
	"github.com/xtls/xray-core/transport"
	"github.com/xtls/xray-core/transport/internet"
	"github.com/xtls/xray-core/transport/internet/reality"
	"github.com/xtls/xray-core/transport/internet/splithttp"
	"github.com/xtls/xray-core/transport/internet/stat"
)

// entry is a fake stealth entry: it accepts TCP connections and holds them.
type entry struct {
	listener net.Listener
	accepted chan net.Conn
}

func newEntry(t *testing.T) *entry {
	t.Helper()
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	e := &entry{listener: listener, accepted: make(chan net.Conn, 16)}
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			e.accepted <- conn
		}
	}()
	t.Cleanup(func() { listener.Close() })
	return e
}

func (e *entry) port() int { return e.listener.Addr().(*net.TCPAddr).Port }

func (e *entry) server() string {
	return serverJSONText("127.0.0.1", e.port(), TransportRaw, "0123", "")
}

func (e *entry) await(t *testing.T, within time.Duration) net.Conn {
	t.Helper()
	select {
	case conn := <-e.accepted:
		t.Cleanup(func() { conn.Close() })
		return conn
	case <-time.After(within):
		t.Fatal("the entry was not dialled")
		return nil
	}
}

// dialled sends from conn to the local entry, as WireGuard retransmits, until e is dialled.
func (e *entry) dialled(t *testing.T, conn *net.UDPConn, to *net.UDPAddr, within time.Duration) net.Conn {
	t.Helper()
	deadline := time.After(within)
	for {
		send(t, conn, to)
		select {
		case accepted := <-e.accepted:
			t.Cleanup(func() { accepted.Close() })
			return accepted
		case <-time.After(200 * time.Millisecond):
		case <-deadline:
			t.Fatal("the entry was not dialled")
			return nil
		}
	}
}

func (e *entry) none(t *testing.T, during time.Duration) {
	t.Helper()
	select {
	case conn := <-e.accepted:
		conn.Close()
		t.Fatal("the entry was dialled")
	case <-time.After(during):
	}
}

// closed waits until the peer closes conn (read ends without data timeout).
func closed(t *testing.T, conn net.Conn, within time.Duration) {
	t.Helper()
	conn.SetReadDeadline(time.Now().Add(within))
	buffer := make([]byte, 4096)
	for {
		if _, err := conn.Read(buffer); err != nil {
			var timeout net.Error
			if errors.As(err, &timeout) && timeout.Timeout() {
				t.Fatal("the session towards the entry stayed open")
			}
			return
		}
	}
}

type recorder struct {
	lock     sync.Mutex
	protect  bool
	fds      []uintptr
	reported []string
}

func (r *recorder) protected() int {
	r.lock.Lock()
	defer r.lock.Unlock()
	return len(r.fds)
}

func (r *recorder) codes() []string {
	r.lock.Lock()
	defer r.lock.Unlock()
	return append([]string(nil), r.reported...)
}

func (r *recorder) has(code string) bool {
	for _, reported := range r.codes() {
		if reported == code {
			return true
		}
	}
	return false
}

func install(t *testing.T) *recorder {
	t.Helper()
	r := &recorder{protect: true}
	Protect = func(fd uintptr) bool {
		r.lock.Lock()
		defer r.lock.Unlock()
		r.fds = append(r.fds, fd)
		return r.protect
	}
	Report = func(code string) {
		r.lock.Lock()
		defer r.lock.Unlock()
		r.reported = append(r.reported, code)
	}
	t.Cleanup(func() {
		StopAll()
		Protect = func(uintptr) bool { return false }
		Report = func(string) {}
	})
	return r
}

// wireGuard is the local WireGuard socket: the only accepted source.
func wireGuard(t *testing.T) *net.UDPConn {
	t.Helper()
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { conn.Close() })
	return conn
}

func start(t *testing.T, wg *net.UDPConn, server string) (int32, *net.UDPAddr) {
	t.Helper()
	config := fmt.Sprintf(`{"wireguard_port":%d,"destination":"203.0.113.10:51820","server":%s}`,
		wg.LocalAddr().(*net.UDPAddr).Port, server)
	handle := Start([]byte(config))
	if handle < 0 {
		t.Fatalf("start: %d", handle)
	}
	port := LocalPort(handle)
	if port <= 0 || port > 65535 {
		t.Fatalf("local port: %d", port)
	}
	return handle, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: int(port)}
}

func send(t *testing.T, conn *net.UDPConn, to *net.UDPAddr) {
	t.Helper()
	if _, err := conn.WriteToUDP([]byte("handshake initiation"), to); err != nil {
		t.Fatal(err)
	}
}

func TestOneInstancePerProcess(t *testing.T) {
	install(t)
	e := newEntry(t)
	wg := wireGuard(t)
	handle, local := start(t, wg, e.server())
	second := Start([]byte(startJSONText(e.server())))
	if second != CodeInstanceExists {
		t.Fatalf("second instance: %d", second)
	}
	if code := Start([]byte(`{}`)); code != CodeConfigInvalid {
		t.Fatalf("invalid configuration: %d", code)
	}
	if LocalPort(handle) != int32(local.Port) || LocalPort(handle+1) != CodeUnknownHandle {
		t.Fatal("local port of another handle")
	}
	if code := Switch(handle+1, []byte(e.server())); code != CodeUnknownHandle {
		t.Fatalf("switch of another handle: %d", code)
	}
	if code := Switch(handle, []byte(`{"address":"127.0.0.1"}`)); code != CodeConfigInvalid {
		t.Fatalf("invalid switch: %d", code)
	}
	Stop(handle + 1) // another handle: ignored
	if LocalPort(handle) != int32(local.Port) {
		t.Fatal("stop of another handle stopped the instance")
	}
	Stop(handle)
	Stop(handle) // idempotent
	if LocalPort(handle) != CodeUnknownHandle {
		t.Fatal("instance still known after stop")
	}
	next, _ := start(t, wg, e.server())
	if next == handle {
		t.Fatal("a handle was reused")
	}
	StopAll()
	StopAll()
	if LocalPort(next) != CodeUnknownHandle {
		t.Fatal("instance still known after stop all")
	}
}

func TestOnlyTheWireGuardSourceIsCarried(t *testing.T) {
	r := install(t)
	e := newEntry(t)
	wg := wireGuard(t)
	_, local := start(t, wg, e.server())
	other := wireGuard(t)
	send(t, other, local)
	e.none(t, 1500*time.Millisecond)
	if !r.has(LogSourceRefused) || r.protected() != 0 {
		t.Fatalf("another source was not refused: %v, %d sockets", r.codes(), r.protected())
	}
	send(t, wg, local)
	e.await(t, 5*time.Second)
	if r.protected() != 1 {
		t.Fatalf("protected sockets: %d", r.protected())
	}
	send(t, other, local)
	e.none(t, time.Second)
}

func TestDialerControllerRefusesAnythingButTheCandidate(t *testing.T) {
	r := install(t)
	socket, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer socket.Close()
	raw, err := socket.SyscallConn()
	if err != nil {
		t.Fatal(err)
	}
	e := newEntry(t)
	candidate := fmt.Sprintf("127.0.0.1:%d", e.port())
	if control("tcp4", candidate, raw) == nil {
		t.Fatal("a socket was allowed without an instance")
	}
	handle, _ := start(t, wireGuard(t), e.server())
	for _, address := range []string{
		fmt.Sprintf("127.0.0.1:%d", e.port()+1), "127.0.0.2:" + candidate[len("127.0.0.1:"):], "198.51.100.24:443", "", "entry.example:443",
	} {
		if control("tcp4", address, raw) == nil {
			t.Fatalf("%q was allowed", address)
		}
	}
	if r.protected() != 0 {
		t.Fatal("a refused socket was protected")
	}
	if err := control("tcp4", candidate, raw); err != nil || r.protected() != 1 {
		t.Fatalf("the candidate was refused: %v", err)
	}
	if err := control("tcp6", "[::ffff:127.0.0.1]"+candidate[len("127.0.0.1"):], raw); err != nil {
		t.Fatalf("the mapped candidate was refused: %v", err)
	}
	r.lock.Lock()
	r.protect = false
	r.lock.Unlock()
	if control("tcp4", candidate, raw) == nil || !r.has(LogProtectFailed) {
		t.Fatal("an unprotected socket was allowed")
	}
	Stop(handle)
	if control("tcp4", candidate, raw) == nil {
		t.Fatal("a socket was allowed after stop")
	}
}

func TestSwitchReplacesTheOutboundOnly(t *testing.T) {
	r := install(t)
	first, second := newEntry(t), newEntry(t)
	wg := wireGuard(t)
	handle, local := start(t, wg, first.server())
	send(t, wg, local)
	old := first.await(t, 5*time.Second)
	if code := Switch(handle, []byte(second.server())); code != 0 {
		t.Fatalf("switch: %d", code)
	}
	closed(t, old, 3*time.Second)
	if LocalPort(handle) != int32(local.Port) {
		t.Fatal("the local entry changed")
	}
	began := time.Now()
	second.dialled(t, wg, local, 5*time.Second)
	t.Logf("next session after %v", time.Since(began))
	first.none(t, 2*time.Second)
	if code := Switch(handle, []byte(serverJSONText("127.0.0.1", second.port(), TransportXHTTP, "", `,"path":"/p"`))); code != 0 {
		t.Fatalf("switch to xhttp: %d", code)
	}
	if r.protected() != 2 {
		t.Fatalf("protected sockets: %d", r.protected())
	}
}

func TestStopLeavesNoSocket(t *testing.T) {
	r := install(t)
	e := newEntry(t)
	wg := wireGuard(t)
	handle, local := start(t, wg, e.server())
	send(t, wg, local)
	session := e.await(t, 5*time.Second)
	began := time.Now()
	Stop(handle)
	if elapsed := time.Since(began); elapsed > stopTimeout+time.Second {
		t.Fatalf("stop took %v", elapsed)
	}
	closed(t, session, 3*time.Second)
	protected := r.protected()
	// The local entry is released: its port can be bound again.
	again, err := net.ListenUDP("udp4", local)
	if err != nil {
		t.Fatalf("the local port was not released: %v", err)
	}
	again.Close()
	// Sessions do not dial again after the stop (their context is cancelled).
	send(t, wg, local)
	e.none(t, 4*time.Second)
	if r.protected() != protected {
		t.Fatal("a socket was opened after stop")
	}
	if _, err := io.ReadAll(session); err == nil {
		// Already closed by the engine: nothing more to read.
	}
}

func (r *recorder) count(code string) int {
	n := 0
	for _, reported := range r.codes() {
		if reported == code {
			n++
		}
	}
	return n
}

func TestStopCancelsPendingDials(t *testing.T) {
	r := install(t)
	// An entry that refuses connections: the VLESS outbound dials it again and again.
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := listener.Addr().(*net.TCPAddr).Port
	listener.Close()
	wg := wireGuard(t)
	handle, local := start(t, wg, serverJSONText("127.0.0.1", port, TransportRaw, "", ""))
	send(t, wg, local)
	deadline := time.Now().Add(5 * time.Second)
	for r.protected() == 0 && time.Now().Before(deadline) {
		time.Sleep(20 * time.Millisecond)
	}
	if r.protected() == 0 {
		t.Fatal("the entry was not dialled")
	}
	Stop(handle)
	protected, refused := r.protected(), r.count(LogDialRefused)
	time.Sleep(4 * time.Second)
	if r.protected() != protected || r.count(LogDialRefused) != refused {
		t.Fatalf("dialled again after stop: %d protected, %d refused", r.protected()-protected, r.count(LogDialRefused)-refused)
	}
}

// silentAddress (RFC 5737) stands for an entry whose network drops every packet.
const silentAddress = "192.0.2.1"

func silentServer(transport string) string {
	extra := ""
	if transport == TransportXHTTP {
		extra = `,"path":"/p"`
	}
	return serverJSONText(silentAddress, 443, transport, "0123", extra)
}

// silentDialer leaves the dials of silentAddress unanswered, as net.Dialer does without any reply:
// each lasts until its context ends, or Xray's 16 seconds. The others go through Xray's dialer.
type silentDialer struct {
	internet.DefaultSystemDialer
	opened, pending atomic.Int32
}

func (d *silentDialer) Dial(ctx context.Context, source xnet.Address, destination xnet.Destination,
	options *internet.SocketConfig) (net.Conn, error) {
	if destination.Address.String() != silentAddress {
		return d.DefaultSystemDialer.Dial(ctx, source, destination, options)
	}
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	d.opened.Add(1)
	d.pending.Add(1)
	defer d.pending.Add(-1)
	ctx, cancel := context.WithTimeout(ctx, 16*time.Second)
	defer cancel()
	<-ctx.Done()
	return nil, ctx.Err()
}

// silence puts a silentDialer behind the engine's dialer until the test ends.
func silence(t *testing.T) *silentDialer {
	t.Helper()
	if err := registerController(); err != nil {
		t.Fatal(err)
	}
	d := new(silentDialer)
	internet.UseAlternativeSystemDialer(&trackingDialer{d})
	t.Cleanup(func() { internet.UseAlternativeSystemDialer(&trackingDialer{&internet.DefaultSystemDialer{}}) })
	return d
}

// The application gives each candidate about eight seconds and WireGuard sends an initiation every
// five: a silent entry must hold neither the next candidate's initiation nor a socket.
func TestSilentEntryIsLeftAtOnce(t *testing.T) {
	for _, transport := range []string{TransportRaw, TransportXHTTP} {
		t.Run(transport, func(t *testing.T) {
			silent := silence(t)
			install(t)
			next := newEntry(t)
			wg := wireGuard(t)
			handle, local := start(t, wg, silentServer(transport))
			dialling := func(opened int32) {
				t.Helper()
				send(t, wg, local)
				if !eventually(5*time.Second, func() bool { return silent.pending.Load() == 1 }) || silent.opened.Load() != opened {
					t.Fatalf("%d dials pending, %d opened", silent.pending.Load(), silent.opened.Load())
				}
			}
			dialling(1)
			if code := Switch(handle, []byte(next.server())); code != 0 {
				t.Fatalf("switch: %d", code)
			}
			abandoned := eventually(time.Second, func() bool { return silent.pending.Load() == 0 })
			// A single initiation, half a second after the switch: WireGuard's next one is five seconds away.
			time.Sleep(500 * time.Millisecond)
			send(t, wg, local)
			next.await(t, 3*time.Second)
			if !abandoned || silent.opened.Load() != 1 {
				t.Fatalf("after the switch: dial abandoned %v, %d opened", abandoned, silent.opened.Load())
			}
			if code := Switch(handle, []byte(silentServer(transport))); code != 0 {
				t.Fatalf("switch back: %d", code)
			}
			time.Sleep(500 * time.Millisecond)
			dialling(2)
			Stop(handle)
			if !eventually(time.Second, func() bool { return silent.pending.Load() == 0 }) || silent.opened.Load() != 2 {
				t.Fatalf("after stop: %d dials pending, %d opened", silent.pending.Load(), silent.opened.Load())
			}
		})
	}
}

// forgetSession takes the running session out of the local entry's table (worker.go), once. The end
// of a session did that to its successor when a datagram opened it between the close of the previous
// connection and its removal: an instant too short to be hit from here.
func forgetSession(t *testing.T) {
	t.Helper()
	handler, err := current.xray.GetFeature(inbound.ManagerType()).(inbound.Manager).GetHandler(context.Background(), inboundTag)
	if err != nil {
		t.Fatal(err)
	}
	worker := reflect.ValueOf(handler).Elem().FieldByName("workers").Index(0).Elem().Elem()
	access := (*sync.RWMutex)(unsafe.Pointer(worker.FieldByName("RWMutex").UnsafeAddr()))
	field := worker.FieldByName("activeConn")
	table := reflect.NewAt(field.Type(), unsafe.Pointer(field.UnsafeAddr())).Elem()
	access.Lock()
	defer access.Unlock()
	if table.Len() != 1 {
		t.Fatalf("%d sessions in the local entry", table.Len())
	}
	table.Clear()
}

// The end of a session must leave the place of the next one alone. Otherwise each datagram of
// WireGuard opens a session that replaces the previous one before it is negotiated, whose end frees
// the new place in turn: the tunnel carries nothing any more.
func TestEndOfASessionLeavesTheNextOneAlone(t *testing.T) {
	for _, transport := range []string{TransportRaw, TransportXHTTP} {
		t.Run(transport, func(t *testing.T) {
			install(t)
			e := newEntry(t)
			wg := wireGuard(t)
			extra := ""
			if transport == TransportXHTTP {
				extra = `,"path":"/p"`
			}
			_, local := start(t, wg, serverJSONText("127.0.0.1", e.port(), transport, "0123", extra))
			send(t, wg, local)
			e.await(t, 5*time.Second)
			forgetSession(t)
			for i := 0; i < 100; i++ {
				send(t, wg, local)
				time.Sleep(5 * time.Millisecond)
			}
			current.guard.lock.Lock()
			sessions := current.guard.session
			current.guard.lock.Unlock()
			if sessions != 2 { // the first one and the one that replaced it
				t.Fatalf("%d sessions for 100 datagrams", sessions)
			}
		})
	}
}

func TestPortInUse(t *testing.T) {
	install(t)
	busy, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer busy.Close()
	previous := pickPort
	attempts := 0
	pickPort = func() (uint16, error) {
		attempts++
		return uint16(busy.LocalAddr().(*net.UDPAddr).Port), nil
	}
	defer func() { pickPort = previous }()
	code := Start([]byte(startJSONText(newEntry(t).server())))
	if code != CodePortUnavailable || attempts != portAttempts {
		t.Fatalf("start on a busy port: %d after %d attempts", code, attempts)
	}
	if allowed.Load() != nil {
		t.Fatal("a failed start left a candidate allowed")
	}
	pickPort = func() (uint16, error) { return 0, syscall.EINVAL }
	if code := Start([]byte(startJSONText(newEntry(t).server()))); code != CodePortUnavailable {
		t.Fatalf("start without a port: %d", code)
	}
}

func TestEntryPortIsNeverTheWireGuardPort(t *testing.T) {
	install(t)
	// WireGuard's ListenPort is chosen free and released by the caller; WireGuard
	// binds it after the entry, so nothing holds it while the entry starts.
	var ports [2]uint16
	var sockets []*net.UDPConn
	for i := range ports {
		socket, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
		if err != nil {
			t.Fatal(err)
		}
		sockets = append(sockets, socket)
		ports[i] = uint16(socket.LocalAddr().(*net.UDPAddr).Port)
	}
	for _, socket := range sockets {
		socket.Close()
	}
	wireGuardPort, freePort := ports[0], ports[1]
	previous := pickPort
	attempts := 0
	// The kernel hands the entry the ListenPort WireGuard has not bound yet.
	pickPort = func() (uint16, error) {
		attempts++
		if attempts == 1 {
			return wireGuardPort, nil
		}
		return freePort, nil
	}
	defer func() { pickPort = previous }()
	e := newEntry(t)
	handle := Start([]byte(fmt.Sprintf(`{"wireguard_port":%d,"destination":"203.0.113.10:51820","server":%s}`,
		wireGuardPort, e.server())))
	if handle < 0 {
		t.Fatalf("start: %d", handle)
	}
	if port := LocalPort(handle); port == int32(wireGuardPort) || port != int32(freePort) || attempts != 2 {
		t.Fatalf("entry port %d, WireGuard port %d, after %d attempts", port, wireGuardPort, attempts)
	}
	Stop(handle)
	attempts = 0
	pickPort = func() (uint16, error) {
		attempts++
		return wireGuardPort, nil
	}
	if code := Start([]byte(fmt.Sprintf(`{"wireguard_port":%d,"destination":"203.0.113.10:51820","server":%s}`,
		wireGuardPort, e.server()))); code != CodePortUnavailable || attempts != portAttempts {
		t.Fatalf("start with only the WireGuard port: %d after %d attempts", code, attempts)
	}
}

// pooled dials e as XHTTP's HTTP/2 transport does for its pool: through Xray's
// system dialer, with a context no session cancels.
func pooled(t *testing.T, e *entry) (net.Conn, net.Conn) {
	t.Helper()
	conn, err := internet.DialSystem(context.Background(), xnet.TCPDestination(xnet.LocalHostIP, xnet.Port(e.port())), nil)
	if err != nil {
		t.Fatalf("pooled dial: %v", err)
	}
	t.Cleanup(func() { conn.Close() })
	// The engine's own sessions may dial e too: take the peer of conn.
	deadline := time.After(5 * time.Second)
	for {
		select {
		case accepted := <-e.accepted:
			t.Cleanup(func() { accepted.Close() })
			if accepted.RemoteAddr().String() == conn.LocalAddr().String() {
				return conn, accepted
			}
		case <-deadline:
			t.Fatal("the pooled connection was not accepted")
			return nil, nil
		}
	}
}

func open(t *testing.T, conn net.Conn, during time.Duration) {
	t.Helper()
	conn.SetReadDeadline(time.Now().Add(during))
	var timeout net.Error
	if _, err := conn.Read(make([]byte, 1)); !errors.As(err, &timeout) || !timeout.Timeout() {
		t.Fatalf("the connection was closed: %v", err)
	}
	conn.SetReadDeadline(time.Time{})
}

func tracked() int {
	connections.lock.Lock()
	defer connections.lock.Unlock()
	return len(connections.open)
}

func TestStopAndSwitchCloseXHTTPConnections(t *testing.T) {
	install(t)
	first, second := newEntry(t), newEntry(t)
	xhttp := func(e *entry) string {
		return serverJSONText("127.0.0.1", e.port(), TransportXHTTP, "", `,"path":"/p","mode":"auto"`)
	}
	wg := wireGuard(t)
	handle, local := start(t, wg, xhttp(first))
	// The XHTTP session itself, then two connections held beyond any session.
	session := first.dialled(t, wg, local, 5*time.Second)
	gone, closedByTransport := pooled(t, first)
	gone.Close()
	closed(t, closedByTransport, 3*time.Second)
	keptClient, kept := pooled(t, first)
	connections.lock.Lock()
	_, goneTracked := connections.open[gone]
	_, keptTracked := connections.open[keptClient]
	connections.lock.Unlock()
	if goneTracked || !keptTracked {
		t.Fatalf("tracked: closed connection %v, open connection %v", goneTracked, keptTracked)
	}
	stale := connectionGeneration()
	if code := Switch(handle, []byte(xhttp(second))); code != 0 {
		t.Fatalf("switch: %d", code)
	}
	closed(t, session, 3*time.Second)
	closed(t, kept, 3*time.Second)
	if tracked() != 0 {
		t.Fatalf("connections of the previous candidate still tracked: %d", tracked())
	}
	// The new candidate's connections stay open until the next change.
	client, current := pooled(t, second)
	open(t, current, 500*time.Millisecond)
	if _, err := client.Write([]byte("x")); err != nil {
		t.Fatalf("a connection of the current candidate was closed: %v", err)
	}
	if _, err := io.ReadFull(current, make([]byte, 1)); err != nil {
		t.Fatal(err)
	}
	// A connection dialled for the previous candidate is closed when its dial returns.
	late, lateAccepted := pooled(t, second)
	connections.lock.Lock()
	delete(connections.open, late)
	connections.lock.Unlock()
	if track(stale, late) {
		t.Fatal("a connection of the previous candidate was tracked")
	}
	closed(t, lateAccepted, 3*time.Second)
	Stop(handle)
	closed(t, current, 3*time.Second)
	if tracked() != 0 {
		t.Fatalf("connections tracked after stop: %d", tracked())
	}
	first.none(t, time.Second)
}

func TestXHTTPPoolsFollowOutboundLifetime(t *testing.T) {
	install(t)
	e := newEntry(t)
	wg := wireGuard(t)
	server := serverJSONText("127.0.0.1", e.port(), TransportXHTTP, "", `,"path":"/p","mode":"auto"`)
	for cycle := 0; cycle < 8; cycle++ {
		handle, local := start(t, wg, server)
		client := e.dialled(t, wg, local, 5*time.Second)
		first := current.guard.dialers
		if first.Len() != 1 {
			t.Fatal("XHTTP did not use the outbound's pool")
		}
		if cycle == 0 {
			// A replacement with the same destination still has its own pool.
			if code := Switch(handle, []byte(server)); code != 0 {
				t.Fatalf("switch: %d", code)
			}
			closed(t, client, 3*time.Second)
			client = e.dialled(t, wg, local, 5*time.Second)
			if first.Len() != 0 || current.guard.dialers.Len() != 1 {
				t.Fatal("switch did not retire only the previous pool")
			}
		}
		active := current.guard.dialers
		Stop(handle)
		closed(t, client, 3*time.Second)
		if active.Len() != 0 || tracked() != 0 {
			t.Fatalf("cycle %d retained %d pools and %d connections", cycle, active.Len(), tracked())
		}
	}
}

// refusals counts the negotiations an entry refused, and those the engine closed.
type refusals struct{ refused, closedByEngine atomic.Int32 }

// refuse makes e refuse every negotiation once it read the ClientHello: it
// closes the connection, or answers without TLS and leaves its side open.
func (e *entry) refuse(t *testing.T, closes bool) *refusals {
	t.Helper()
	r := new(refusals)
	one := func(conn net.Conn) {
		defer conn.Close()
		if _, err := conn.Read(make([]byte, 4096)); err != nil {
			return
		}
		if closes {
			conn.Close()
			r.refused.Add(1)
			return
		}
		conn.Write([]byte("HTTP/1.1 400 Bad Request\r\n\r\n"))
		r.refused.Add(1)
		conn.SetReadDeadline(time.Now().Add(10 * time.Second))
		_, err := io.Copy(io.Discard, conn)
		var timeout net.Error
		if !errors.As(err, &timeout) || !timeout.Timeout() {
			r.closedByEngine.Add(1)
		}
	}
	go func() {
		for {
			select {
			case conn := <-e.accepted:
				go one(conn)
			case <-t.Context().Done():
				return
			}
		}
	}()
	return r
}

// eventually waits for done, at most within.
func eventually(within time.Duration, done func() bool) bool {
	for deadline := time.Now().Add(within); !done(); time.Sleep(10 * time.Millisecond) {
		if time.Now().After(deadline) {
			return false
		}
	}
	return true
}

func TestRefusedNegotiationsLeaveNoConnection(t *testing.T) {
	const negotiations = 5
	for _, transport := range []string{TransportRaw, TransportXHTTP} {
		for _, closes := range []bool{true, false} {
			name, extra := transport+", closed by the entry", ""
			if !closes {
				name = transport + ", left open by the entry"
			}
			if transport == TransportXHTTP {
				extra = `,"path":"/p"`
			}
			t.Run(name, func(t *testing.T) {
				install(t)
				e := newEntry(t)
				r := e.refuse(t, closes)
				wg := wireGuard(t)
				_, local := start(t, wg, serverJSONText("127.0.0.1", e.port(), transport, "0123", extra))
				opened := map[net.Conn]struct{}{}
				if !eventually(15*time.Second, func() bool {
					send(t, wg, local)
					connections.lock.Lock()
					for conn := range connections.open {
						opened[conn] = struct{}{}
					}
					connections.lock.Unlock()
					return r.refused.Load() >= negotiations
				}) {
					t.Fatalf("negotiations refused: %d", r.refused.Load())
				}
				// Neither Stop nor Switch: the failure alone releases them.
				held := func() (n int) {
					for conn := range opened {
						if !isClosed(conn) {
							n++
						}
					}
					return n
				}
				if !eventually(5*time.Second, func() bool { return held() == 0 && tracked() == 0 }) {
					t.Fatalf("after %d refused negotiations: %d connections open, %d tracked", r.refused.Load(), held(), tracked())
				}
				if !closes && !eventually(time.Second, func() bool { return r.closedByEngine.Load() == r.refused.Load() }) {
					t.Fatalf("the entry saw %d of its %d connections closed", r.closedByEngine.Load(), r.refused.Load())
				}
			})
		}
	}
}

// siteCertificate is the self-signed certificate of www.exemple.test: one for
// the whole process, since x509 accepts fallback roots only once.
var siteCertificate = sync.OnceValue(func() tls.Certificate {
	key := common.Must2(ecdsa.GenerateKey(elliptic.P256(), rand.Reader))
	template := &x509.Certificate{
		SerialNumber: big.NewInt(1), DNSNames: []string{"www.exemple.test"}, IsCA: true, BasicConstraintsValid: true,
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(24 * time.Hour),
	}
	der := common.Must2(x509.CreateCertificate(rand.Reader, template, template, key.Public(), key))
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key, Leaf: common.Must2(x509.ParseCertificate(der))}
})

var trustSiteCertificate = sync.OnceFunc(func() {
	roots := x509.NewCertPool()
	roots.AddCert(siteCertificate().Leaf)
	x509.SetFallbackRoots(roots)
})

// site is a local TLS site for www.exemple.test. closed counts the connections
// that ended, all of them by the client's side until the test does.
func site(t *testing.T) (server *httptest.Server, requests, closed *atomic.Int32) {
	t.Helper()
	requests, closed = new(atomic.Int32), new(atomic.Int32)
	server = httptest.NewUnstartedServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { requests.Add(1) }))
	server.EnableHTTP2 = true
	server.TLS = &tls.Config{MinVersion: tls.VersionTLS13, Certificates: []tls.Certificate{siteCertificate()}}
	server.Config.ErrorLog = log.New(io.Discard, "", 0)
	server.Config.ConnState = func(_ net.Conn, state http.ConnState) {
		if state == http.StateClosed {
			closed.Add(1)
		}
	}
	server.StartTLS()
	t.Cleanup(server.Close)
	return server, requests, closed
}

func TestXHTTPConnectionIsReusedByTheNextSession(t *testing.T) {
	r := install(t)
	// Xray's own XHTTP server behind REALITY, which borrows a local site.
	borrowed, _, _ := site(t)
	key, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	free, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := free.Addr().(*net.TCPAddr).Port
	free.Close()
	sessions := make(chan stat.Connection, 16)
	listener, err := splithttp.ListenXH(t.Context(), xnet.LocalHostIP, xnet.Port(port), &internet.MemoryStreamConfig{
		ProtocolName:     "splithttp",
		ProtocolSettings: splitHTTPConfig(&Server{Path: "/p", MaxConnections: 1}),
		SecuritySettings: &reality.Config{
			Type: "tcp", Dest: borrowed.Listener.Addr().String(), ServerNames: []string{"www.exemple.test"},
			PrivateKey: key.Bytes(), ShortIds: [][]byte{{0x01, 0x23, 0, 0, 0, 0, 0, 0}},
		},
	}, func(conn stat.Connection) { sessions <- conn })
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	wg := wireGuard(t)
	server := serverJSONText("127.0.0.1", port, TransportXHTTP, "0123", `,"path":"/p","max_parallel_connections":1`)
	handle, local := start(t, wg, strings.Replace(server, testPublicKey, base64.RawURLEncoding.EncodeToString(key.PublicKey().Bytes()), 1))
	// carried returns the next session once it carried WireGuard's datagram. Only
	// one is sent: REALITY's server may hold its first negotiation for five
	// seconds, and any datagram left over would open a session of its own.
	carried := func() stat.Connection {
		t.Helper()
		send(t, wg, local)
		var conn stat.Connection
		select {
		case conn = <-sessions:
		case <-time.After(20 * time.Second):
			t.Fatalf("no XHTTP session reached the entry: %v", r.codes())
		}
		var read []byte
		buffer := make([]byte, 4096)
		for !bytes.Contains(read, []byte("handshake initiation")) {
			n, err := conn.Read(buffer)
			if read = append(read, buffer[:n]...); err != nil {
				t.Fatalf("the session ended after %q: %v", read, err)
			}
		}
		return conn
	}
	first := carried()
	first.Close()
	guard := current.guard
	if !eventually(5*time.Second, func() bool {
		guard.lock.Lock()
		defer guard.lock.Unlock()
		return guard.cancel == nil
	}) {
		t.Fatal("the first session did not end")
	}
	if tracked() != 1 || r.protected() != 1 {
		t.Fatalf("after the first session: %d connections tracked, %d opened", tracked(), r.protected())
	}
	second := carried()
	if first.RemoteAddr().String() != second.RemoteAddr().String() || r.protected() != 1 {
		t.Fatalf("the next session opened another connection: %d opened", r.protected())
	}
	Stop(handle)
	if tracked() != 0 {
		t.Fatalf("connections tracked after stop: %d", tracked())
	}
}

// A valid certificate that is not REALITY's means that a real site answered:
// Xray then browses it, as a web browser would. Closing that connection at once
// would tell the two apart, so it lives until the site, a switch or a stop
// closes it.
func TestRealSiteKeepsItsBrowserLikeConnection(t *testing.T) {
	r := install(t)
	real, requests, closed := site(t)
	t.Setenv("GODEBUG", "x509usefallbackroots=1")
	trustSiteCertificate()
	wg := wireGuard(t)
	handle, local := start(t, wg, serverJSONText("127.0.0.1", real.Listener.Addr().(*net.TCPAddr).Port, TransportRaw, "0123", ""))
	send(t, wg, local)
	// The outbound dials five times, then gives the session up.
	if !eventually(10*time.Second, func() bool { return requests.Load() == 5 }) {
		t.Fatalf("the site was browsed %d times: %v", requests.Load(), r.codes())
	}
	time.Sleep(1500 * time.Millisecond)
	if closed.Load() != 0 || tracked() != 5 {
		t.Fatalf("%d browser-like connections closed, %d tracked", closed.Load(), tracked())
	}
	Stop(handle)
	if !eventually(3*time.Second, func() bool { return closed.Load() == 5 }) || tracked() != 0 {
		t.Fatalf("after stop: %d connections closed, %d tracked", closed.Load(), tracked())
	}
}

// moveCivilClock is reading as time.Now gives it once the civil clock moved by
// delta: the monotonic reading it also holds does not change.
func moveCivilClock(t *testing.T, reading time.Time, delta time.Duration) time.Time {
	t.Helper()
	moved := reading
	// Civil seconds sit above the 30 bits of the nanoseconds (package time).
	wall := (*uint64)(unsafe.Pointer(&moved))
	*wall += uint64(int64(delta/time.Second)) << 30
	if moved.Round(0).Sub(reading.Round(0)) != delta || moved.Sub(reading) != 0 {
		t.Fatalf("time.Time has another layout: civil %v, monotonic %v", moved.Round(0).Sub(reading.Round(0)), moved.Sub(reading))
	}
	return moved
}

func TestLogLimitIgnoresTheCivilClock(t *testing.T) {
	r := install(t)
	began := time.Now()
	previousNow, previousLog := logNow, lastLog.Swap(0)
	defer func() { logNow = previousNow; lastLog.Store(previousLog) }()
	report := func(after, civil time.Duration) int {
		reading := moveCivilClock(t, began.Add(after), civil)
		logNow = func() time.Time { return reading }
		var calls sync.WaitGroup
		for range 32 {
			calls.Go(func() { quietLog{}.Handle(&xlog.GeneralMessage{Severity: xlog.Severity_Error}) })
		}
		calls.Wait()
		return r.count(LogXrayError)
	}
	for _, step := range []struct {
		name         string
		after, civil time.Duration
		reported     int
	}{
		{"first message", 0, 0, 1},
		{"within a second", 900 * time.Millisecond, 0, 1},
		{"clock set back within the second", 950 * time.Millisecond, -time.Hour, 1},
		{"a second later, clock set back", time.Second, -time.Hour, 2},
		{"clock set forward within the second", 1500 * time.Millisecond, time.Hour, 2},
		{"a second later, clock set forward", 2 * time.Second, time.Hour, 3},
		{"a second later, clock right again", 3 * time.Second, 0, 4},
	} {
		if reported := report(step.after, step.civil); reported != step.reported {
			t.Fatalf("%s: %d codes reported, %d expected", step.name, reported, step.reported)
		}
	}
}

func TestVersion(t *testing.T) {
	if Version() != "26.11.9" {
		t.Fatalf("version: %s", Version())
	}
}

// answering stands for the candidate behind a guard: each datagram of
// WireGuard is answered at once, as a node answers a handshake initiation.
type answering struct {
	outbound.Handler
}

const reply = "handshake response"

func (answering) Dispatch(ctx context.Context, link *transport.Link) {
	go func() {
		<-ctx.Done()
		common.Interrupt(link.Reader)
		common.Interrupt(link.Writer)
	}()
	for {
		mb, err := link.Reader.ReadMultiBuffer()
		if err != nil {
			return
		}
		buf.ReleaseMulti(mb)
		if ctx.Err() != nil {
			return // replaced: a switch cancelled the session
		}
		if link.Writer.WriteMultiBuffer(buf.MultiBuffer{buf.FromBytes([]byte(reply))}) != nil {
			return
		}
	}
}

// answer puts answering behind the current guard of handle, before any session.
func answer(t *testing.T, handle int32) {
	t.Helper()
	lock.Lock()
	defer lock.Unlock()
	if current == nil || current.handle != handle || current.guard == nil {
		t.Fatal("no guard to answer through")
	}
	current.guard.Handler = answering{current.guard.Handler}
}

// exchange sends from wg, as WireGuard retransmits, until replies come back
// through the entry. It checks the count read as soon as the first reply is
// received, then returns the replies WireGuard received in all.
func exchange(t *testing.T, wg *net.UDPConn, local *net.UDPAddr, handle int32) int64 {
	t.Helper()
	buffer := make([]byte, 64)
	received := int64(0)
	deadline := time.Now().Add(5 * time.Second)
	for received == 0 {
		if time.Now().After(deadline) {
			t.Fatal("no reply reached WireGuard")
		}
		send(t, wg, local)
		wg.SetReadDeadline(time.Now().Add(200 * time.Millisecond))
		n, from, err := wg.ReadFromUDP(buffer)
		if err != nil {
			continue
		}
		if from.Port != local.Port || string(buffer[:n]) != reply {
			t.Fatalf("unexpected datagram from %v: %q", from, buffer[:n])
		}
		received++
		if count := DownlinkPackets(handle); count < 1 {
			t.Fatalf("a reply reached WireGuard before it was counted: %d", count)
		}
	}
	for {
		wg.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
		if _, _, err := wg.ReadFromUDP(buffer); err != nil {
			break
		}
		received++
	}
	wg.SetReadDeadline(time.Time{})
	return received
}

func TestDownlinkPacketsCountWhatReachesWireGuardSinceStartOrSwitch(t *testing.T) {
	install(t)
	first, second := newEntry(t), newEntry(t)
	wg := wireGuard(t)
	handle, local := start(t, wg, first.server())
	if count := DownlinkPackets(handle); count != 0 {
		t.Fatalf("count after start: %d", count)
	}
	if count := DownlinkPackets(handle + 1); count != CodeUnknownHandle {
		t.Fatalf("count of another handle: %d", count)
	}
	answer(t, handle)
	if received, count := exchange(t, wg, local, handle), DownlinkPackets(handle); count != received {
		t.Fatalf("replies received %d, counted %d", received, count)
	}
	if code := Switch(handle, []byte(second.server())); code != 0 {
		t.Fatalf("switch: %d", code)
	}
	if count := DownlinkPackets(handle); count != 0 {
		t.Fatalf("count after switch: %d", count)
	}
	answer(t, handle)
	if received, count := exchange(t, wg, local, handle), DownlinkPackets(handle); count != received {
		t.Fatalf("replies of the new candidate received %d, counted %d", received, count)
	}
	Stop(handle)
	if count := DownlinkPackets(handle); count != CodeUnknownHandle {
		t.Fatalf("count after stop: %d", count)
	}
	next, _ := start(t, wg, first.server())
	if count := DownlinkPackets(next); count != 0 {
		t.Fatalf("count after a new start: %d", count)
	}
}

// probe is the inbound's writer towards WireGuard: it records the count seen
// when each datagram is written.
type probe struct {
	packets     *atomic.Int64
	seen        []int64
	closed      bool
	interrupted bool
}

func (p *probe) WriteMultiBuffer(mb buf.MultiBuffer) error {
	for _, b := range mb {
		if !b.IsEmpty() {
			p.seen = append(p.seen, p.packets.Load())
		}
	}
	buf.ReleaseMulti(mb)
	return nil
}

func (p *probe) Close() error { p.closed = true; return nil }

func (p *probe) Interrupt() { p.interrupted = true }

type writing struct {
	outbound.Handler
	batches []buf.MultiBuffer
}

func (w writing) Dispatch(ctx context.Context, link *transport.Link) {
	for _, mb := range w.batches {
		link.Writer.WriteMultiBuffer(mb)
	}
	common.Close(link.Writer)
	common.Interrupt(link.Writer)
}

func TestDownlinkCountsEachDatagramBeforeItIsWritten(t *testing.T) {
	datagram := func() *buf.Buffer { return buf.FromBytes([]byte(reply)) }
	handler := writing{batches: []buf.MultiBuffer{{datagram(), datagram()}, {buf.New()}, {datagram()}}}
	g := newGuard(handler, 51001)
	inner := &probe{packets: &g.downlink}
	ctx := session.ContextWithInbound(context.Background(),
		&session.Inbound{Source: xnet.UDPDestination(xnet.LocalHostIP, 51001)})
	g.Dispatch(ctx, &transport.Link{Writer: inner})
	if fmt.Sprint(inner.seen) != "[2 2 3]" || g.downlink.Load() != 3 {
		t.Fatalf("counts seen by the writes: %v, count %d", inner.seen, g.downlink.Load())
	}
	if !inner.closed || !inner.interrupted {
		t.Fatalf("closed %v, interrupted %v: the inbound's writer was not reached", inner.closed, inner.interrupted)
	}
	other := &probe{packets: &g.downlink}
	g.Dispatch(session.ContextWithInbound(context.Background(),
		&session.Inbound{Source: xnet.UDPDestination(xnet.LocalHostIP, 51002)}), &transport.Link{Writer: other})
	if len(other.seen) != 0 || g.downlink.Load() != 3 {
		t.Fatal("a session of another source was carried")
	}
}
