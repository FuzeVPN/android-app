/* SPDX-License-Identifier: Apache-2.0
 *
 * The one Xray-core instance of the process. libwg-go's JNI glue
 * (xray-android.go) exposes it to com.fuzevpn.android.stealth.XrayNative.
 *
 * - One instance per process: its local UDP entry (127.0.0.1, port chosen
 *   here) is never released while the tunnel lives. A change of candidate
 *   replaces the outbound only.
 * - Only the datagrams of 127.0.0.1:<wireguard_port> are carried; at most one
 *   outbound session is active.
 * - Closed by default: the dialer controller refuses every socket without an
 *   active instance, or towards another address than the current candidate's,
 *   and every other socket must be protected (VpnService.protect) or fails.
 * - Stopping cancels the instance's context first, so that no session dials
 *   again after Close.
 * - Every connection the dialer opens is tracked: stopping or switching
 *   closes those of the previous candidate, including the ones a transport
 *   keeps in a pool beyond its sessions (XHTTP's HTTP/2 connections), and
 *   interrupts its pending dials. One whose REALITY negotiation fails is closed
 *   at once (xray-udp-queue.patch).
 * - A cancelled session gives its place back at once, whatever its transport
 *   still waits for: the next datagram of WireGuard is the next candidate's.
 *   Its end then frees its own place only (xray-udp-queue.patch): each datagram
 *   would otherwise open a session that ends the previous one.
 * - The datagrams handed to the WireGuard source are counted from the last
 *   Start or Switch (DownlinkPackets), each before it is written: a handshake
 *   WireGuard sees while the count is 0 did not come through the current
 *   candidate (a reply to a direct initiation, for instance).
 * - Nothing of Xray's text reaches the system log: it contains addresses.
 */

package stealth

import (
	"context"
	"errors"
	"math"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/xtls/xray-core/common"
	"github.com/xtls/xray-core/common/buf"
	xlog "github.com/xtls/xray-core/common/log"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/outbound"
	"github.com/xtls/xray-core/transport"
	"github.com/xtls/xray-core/transport/internet"

	// The features the configuration names, and nothing else (no main/distro/all).
	_ "github.com/xtls/xray-core/app/dispatcher"
	_ "github.com/xtls/xray-core/app/proxyman/inbound"
	_ "github.com/xtls/xray-core/app/proxyman/outbound"
	_ "github.com/xtls/xray-core/proxy/dokodemo"
	_ "github.com/xtls/xray-core/proxy/vless/outbound"
	_ "github.com/xtls/xray-core/transport/internet/reality"
	"github.com/xtls/xray-core/transport/internet/splithttp"
	_ "github.com/xtls/xray-core/transport/internet/tcp"
)

// Codes of XrayNative (furtif contract §1.2).
const (
	CodeConfigInvalid      = -1
	CodePortUnavailable    = -2
	CodeStartFailed        = -3
	CodeProtectUnavailable = -4
	CodeInstanceExists     = -5
	CodeUnknownHandle      = -6
)

// Fixed codes written to the system log, never Xray's text.
const (
	LogXrayError       = "xray_error"
	LogXrayWarning     = "xray_warning"
	LogSourceRefused   = "xray_source_refused"
	LogDialRefused     = "xray_dial_refused"
	LogProtectFailed   = "xray_protect_failed"
	LogStopTimeout     = "xray_stop_timeout"
	LogControllerError = "xray_controller_unavailable"
)

const (
	stopTimeout   = 2 * time.Second
	portAttempts  = 3
	logRateWindow = time.Second
)

// Protect takes a socket out of the VPN (VpnService.protect): true once done.
// Replaced by the JNI glue; nothing is protected until then.
var Protect = func(fd uintptr) bool { return false }

// Report writes one fixed code to the system log. Replaced by the JNI glue.
var Report = func(code string) {}

// pickPort chooses the local UDP port of the entry; replaced by tests.
var pickPort = func() (uint16, error) {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return 0, err
	}
	defer conn.Close()
	return uint16(conn.LocalAddr().(*net.UDPAddr).Port), nil
}

type instance struct {
	handle        int32
	cancel        context.CancelFunc
	xray          *core.Instance
	outbounds     outbound.Manager
	localPort     uint16
	wireGuardPort uint16
	guard         *guard
}

var (
	lock       sync.Mutex
	current    *instance
	nextHandle int32
	// The only address any Xray socket may reach; nil without an instance.
	allowed        atomic.Pointer[netip.AddrPort]
	controllerOnce sync.Once
	controllerErr  error
)

func init() {
	// Without a handler of ours, Xray logs everything to stdout at Debug,
	// addresses included. This holds for the whole process.
	xlog.RegisterHandler(quietLog{})
}

type quietLog struct{}

var (
	// logNow is replaced by tests.
	logNow = time.Now
	// The rate limit counts from logEpoch on the monotonic clock: a civil clock
	// set back must not mute the log. The first code is never held back.
	logEpoch = time.Now().Add(-logRateWindow)
	lastLog  atomic.Int64
)

func (quietLog) Handle(message xlog.Message) {
	general, ok := message.(*xlog.GeneralMessage)
	if !ok || general.Severity > xlog.Severity_Warning {
		return // access messages and anything below Warning
	}
	now := int64(logNow().Sub(logEpoch))
	last := lastLog.Load()
	if now-last < int64(logRateWindow) || !lastLog.CompareAndSwap(last, now) {
		return
	}
	if general.Severity == xlog.Severity_Error {
		Report(LogXrayError)
	} else {
		Report(LogXrayWarning)
	}
}

// Severity makes Xray skip formatting below Warning.
func (quietLog) Severity() xlog.Severity { return xlog.Severity_Warning }

// control is the process-wide dialer controller of Xray.
func control(network, address string, conn syscall.RawConn) error {
	target := allowed.Load()
	destination, err := netip.ParseAddrPort(address)
	if target == nil || err != nil ||
		netip.AddrPortFrom(destination.Addr().Unmap(), destination.Port()) != *target {
		Report(LogDialRefused)
		return errors.New("stealth: socket refused")
	}
	protected := false
	if err := conn.Control(func(fd uintptr) { protected = Protect(fd) }); err != nil || !protected {
		Report(LogProtectFailed)
		return errors.New("stealth: socket not protected")
	}
	return nil
}

func registerController() error {
	controllerOnce.Do(func() {
		controllerErr = internet.RegisterDialerController(control)
		if controllerErr != nil {
			Report(LogControllerError)
			return
		}
		// Registered after the controller: Xray accepts a controller only while
		// its default dialer is in place, and the tracking dialer still dials
		// through it, controllers included.
		internet.UseAlternativeSystemDialer(&trackingDialer{&internet.DefaultSystemDialer{}})
	})
	return controllerErr
}

// connections are the sockets the dialer opened for the current candidate.
// Sessions are cancelled by their context, but a transport may keep a
// connection beyond them: XHTTP pools its HTTP/2 connections across sessions,
// idle for up to 300 s with keepalive pings, and dials them with a context that
// no session cancels. Each change of candidate (switch, stop) starts a new
// generation and ends the previous one: its pending dials and its connections.
var connections = struct {
	lock       sync.Mutex
	generation context.Context // done once the generation ended
	end        context.CancelFunc
	open       map[net.Conn]struct{}
}{generation: context.Background(), end: func() {}}

// newConnectionGeneration starts a new generation and returns what ends the
// previous one, for the caller to call once their sessions are cancelled (a
// session whose dial or connection breaks first may dial again). A dial of the
// previous generation that succeeds all the same is closed when it returns.
func newConnectionGeneration() (endPrevious func()) {
	connections.lock.Lock()
	defer connections.lock.Unlock()
	end, open := connections.end, connections.open
	connections.generation, connections.end = context.WithCancel(context.Background())
	connections.open = nil
	return func() {
		end()
		for conn := range open {
			conn.Close()
		}
	}
}

func connectionGeneration() context.Context {
	connections.lock.Lock()
	defer connections.lock.Unlock()
	return connections.generation
}

// isClosed tells whether conn was closed already (by its transport).
func isClosed(conn net.Conn) bool {
	raw, ok := conn.(syscall.Conn)
	if !ok {
		return false
	}
	control, err := raw.SyscallConn()
	return err != nil || control.Control(func(uintptr) {}) != nil
}

// forgetClosed drops the connections their transport closed: the table holds
// only live connections of the current candidate. The caller holds the lock.
func forgetClosed() {
	for conn := range connections.open {
		if isClosed(conn) {
			delete(connections.open, conn)
		}
	}
}

// track keeps conn until the next change of candidate, or closes it if that
// change already happened while it was being dialled.
func track(generation context.Context, conn net.Conn) bool {
	connections.lock.Lock()
	defer connections.lock.Unlock()
	if generation != connections.generation {
		conn.Close()
		return false
	}
	if connections.open == nil {
		connections.open = make(map[net.Conn]struct{})
	}
	forgetClosed()
	connections.open[conn] = struct{}{}
	return true
}

// trackingDialer is Xray's default system dialer (replaced by tests) whose
// connections are tracked. They are returned unwrapped: transports type-assert
// them.
type trackingDialer struct {
	internet.SystemDialer
}

func (d *trackingDialer) Dial(ctx context.Context, source xnet.Address, destination xnet.Destination,
	options *internet.SocketConfig) (net.Conn, error) {
	generation := connectionGeneration()
	ctx, cancel := context.WithCancel(ctx)
	defer cancel() // no effect on a connection already established
	defer context.AfterFunc(generation, cancel)()
	conn, err := d.SystemDialer.Dial(ctx, source, destination, options)
	if err != nil {
		return nil, err
	}
	if !track(generation, conn) {
		return nil, errors.New("stealth: candidate changed while dialling")
	}
	return conn, nil
}

// guard is the outbound handler as the manager sees it: it carries the
// sessions of the WireGuard source only, at most one at a time, and its Close
// cancels them, so that a switch leaves nothing towards the old candidate.
// Each guard counts the datagrams its sessions hand to the WireGuard source:
// a new guard at Start and at Switch is a count that starts from 0, and a late
// datagram of the previous candidate never adds to the current count.
type guard struct {
	outbound.Handler
	source   xnet.Destination
	downlink atomic.Int64
	dialers  *splithttp.DialerCache

	lock    sync.Mutex
	closed  bool
	session uint64
	cancel  context.CancelFunc
}

// downlinkWriter is the writer of a session towards the WireGuard source
// (dokodemo writes each buffer as one datagram, synchronously): every datagram
// is counted before it is written, so that WireGuard cannot see a reply that
// DownlinkPackets does not count yet.
type downlinkWriter struct {
	buf.Writer
	packets *atomic.Int64
}

func (w *downlinkWriter) WriteMultiBuffer(mb buf.MultiBuffer) error {
	for _, b := range mb {
		if b != nil && !b.IsEmpty() {
			w.packets.Add(1)
		}
	}
	return w.Writer.WriteMultiBuffer(mb)
}

// Close and Interrupt reach the inbound's writer, as without the counter.
func (w *downlinkWriter) Close() error { return common.Close(w.Writer) }

func (w *downlinkWriter) Interrupt() { common.Interrupt(w.Writer) }

func newGuard(handler outbound.Handler, wireGuardPort uint16) *guard {
	return &guard{
		Handler: handler,
		source:  xnet.UDPDestination(xnet.LocalHostIP, xnet.Port(wireGuardPort)),
		dialers: splithttp.NewDialerCache(),
	}
}

func drop(link *transport.Link) {
	common.Interrupt(link.Writer)
	common.Interrupt(link.Reader)
}

func (g *guard) Dispatch(ctx context.Context, link *transport.Link) {
	inbound := session.InboundFromContext(ctx)
	if inbound == nil || inbound.Source.Network != g.source.Network || inbound.Source.Port != g.source.Port ||
		inbound.Source.Address == nil || !inbound.Source.Address.Family().IsIP() ||
		!inbound.Source.Address.IP().Equal(g.source.Address.IP()) {
		Report(LogSourceRefused)
		drop(link)
		return
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	g.lock.Lock()
	if g.closed {
		g.lock.Unlock()
		drop(link)
		return
	}
	if g.cancel != nil {
		g.cancel() // a newer session replaces the older one
	}
	g.session++
	session := g.session
	g.cancel = cancel
	g.lock.Unlock()
	defer func() {
		g.lock.Lock()
		if g.session == session {
			g.cancel = nil
		}
		g.lock.Unlock()
	}()
	finished := make(chan struct{})
	go func() {
		defer close(finished)
		// All sessions of this candidate share its XHTTP pool and limits. A new
		// guard never inherits the previous candidate's settings or clients.
		g.Handler.Dispatch(g.dialers.WithContext(ctx), &transport.Link{Reader: link.Reader, Writer: &downlinkWriter{Writer: link.Writer, packets: &g.downlink}})
		// The session's own connections are closed by now; XHTTP's pooled ones
		// stay open for the next session.
		connections.lock.Lock()
		forgetClosed()
		connections.lock.Unlock()
	}()
	// Until this returns, the inbound gives this session every datagram of
	// WireGuard. The outbound may outlive its cancellation (VLESS sleeps between
	// its dials, XHTTP waits for its connection): it then ends on its own.
	select {
	case <-finished:
	case <-ctx.Done():
		drop(link)
	}
}

func (g *guard) retire() {
	g.lock.Lock()
	g.closed = true
	if g.cancel != nil {
		g.cancel()
		g.cancel = nil
	}
	g.lock.Unlock()
	g.dialers.Close()
}

func (g *guard) Close() error {
	g.retire()
	return g.Handler.Close()
}

func isAddressInUse(err error) bool {
	var errno syscall.Errno
	// 10048 is WSAEADDRINUSE, for tests on a Windows host.
	return errors.As(err, &errno) && (errno == syscall.EADDRINUSE || errno == 10048)
}

func newInstance(config *StartConfig, localPort uint16) (*instance, error) {
	ctx, cancel := context.WithCancel(context.Background())
	xray, err := core.NewWithContext(ctx, InstanceConfig(config, localPort))
	if err != nil {
		cancel()
		return nil, err
	}
	created := &instance{cancel: cancel, xray: xray, localPort: localPort, wireGuardPort: config.WireGuardPort}
	created.outbounds, _ = xray.GetFeature(outbound.ManagerType()).(outbound.Manager)
	handler := (outbound.Handler)(nil)
	if created.outbounds != nil {
		handler = created.outbounds.GetHandler(outboundTag)
	}
	if handler == nil {
		created.shutdown()
		return nil, errors.New("stealth: no outbound")
	}
	created.guard = newGuard(handler, config.WireGuardPort)
	created.outbounds.RemoveHandler(ctx, outboundTag)
	if err := created.outbounds.AddHandler(ctx, created.guard); err != nil {
		created.shutdown()
		return nil, err
	}
	if err := xray.Start(); err != nil {
		created.shutdown()
		return nil, err
	}
	return created, nil
}

// shutdown cancels every session, then closes the instance within stopTimeout.
func (i *instance) shutdown() {
	i.cancel()
	if i.guard != nil {
		// Release the pool even if closing the core times out.
		i.guard.retire()
	}
	done := make(chan struct{})
	go func() {
		i.xray.Close()
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(stopTimeout):
		Report(LogStopTimeout)
	}
}

// Start starts the process's only instance from the JSON of xrayStart.
func Start(data []byte) int32 {
	config, err := DecodeStart(data)
	if err != nil {
		return CodeConfigInvalid
	}
	lock.Lock()
	defer lock.Unlock()
	if current != nil {
		return CodeInstanceExists
	}
	if registerController() != nil {
		return CodeStartFailed
	}
	target := config.Server.AddrPort()
	allowed.Store(&target)
	newConnectionGeneration()()
	for attempt := 0; attempt < portAttempts; attempt++ {
		port, err := pickPort()
		// WireGuard binds its ListenPort after this entry: the kernel may have
		// given the entry that port, chosen free and released by the caller.
		if err != nil || port == 0 || port == config.WireGuardPort {
			continue
		}
		created, err := newInstance(config, port)
		if err != nil {
			if isAddressInUse(err) {
				continue
			}
			allowed.Store(nil)
			return CodeStartFailed
		}
		created.handle = nextHandle
		if nextHandle == math.MaxInt32 {
			nextHandle = 0
		} else {
			nextHandle++
		}
		current = created
		return created.handle
	}
	allowed.Store(nil)
	return CodePortUnavailable
}

// LocalPort is the UDP port of the instance's entry on 127.0.0.1.
func LocalPort(handle int32) int32 {
	lock.Lock()
	defer lock.Unlock()
	if current == nil || current.handle != handle {
		return CodeUnknownHandle
	}
	return int32(current.localPort)
}

// DownlinkPackets is the number of datagrams the instance handed to the
// WireGuard source since its Start or its last Switch: 0 until the current
// candidate answers.
func DownlinkPackets(handle int32) int64 {
	lock.Lock()
	defer lock.Unlock()
	if current == nil || current.handle != handle {
		return CodeUnknownHandle
	}
	if current.guard == nil {
		return 0 // a failed switch: no candidate carries anything
	}
	return current.guard.downlink.Load()
}

// Switch replaces the outbound with another candidate, in the same instance.
func Switch(handle int32, data []byte) int32 {
	server, err := DecodeServer(data)
	if err != nil {
		return CodeConfigInvalid
	}
	lock.Lock()
	defer lock.Unlock()
	if current == nil || current.handle != handle {
		return CodeUnknownHandle
	}
	created, err := core.CreateObject(current.xray, OutboundConfig(server))
	handler, ok := created.(outbound.Handler)
	if err != nil || !ok {
		return CodeStartFailed
	}
	replacement := newGuard(handler, current.wireGuardPort)
	previous := current.guard
	target := server.AddrPort()
	// From here on, the previous candidate cannot be dialled again. Its pending
	// dials and its connections, pooled ones included, end once its sessions do.
	allowed.Store(&target)
	endPrevious := newConnectionGeneration()
	ctx := context.Background()
	current.outbounds.RemoveHandler(ctx, outboundTag)
	err = current.outbounds.AddHandler(ctx, replacement)
	if previous != nil {
		previous.Close()
	}
	endPrevious()
	if err != nil {
		allowed.Store(nil)
		replacement.Close()
		current.guard = nil
		return CodeStartFailed
	}
	current.guard = replacement
	return 0
}

// Stop stops the instance of handle; anything else is ignored.
func Stop(handle int32) {
	lock.Lock()
	defer lock.Unlock()
	if current != nil && current.handle == handle {
		stopCurrent()
	}
}

// StopAll stops any instance of the process.
func StopAll() {
	lock.Lock()
	defer lock.Unlock()
	if current != nil {
		stopCurrent()
	}
}

func stopCurrent() {
	stopping := current
	current = nil
	allowed.Store(nil)
	endPrevious := newConnectionGeneration()
	stopping.cancel() // sessions first, then their dials and connections
	endPrevious()
	stopping.shutdown()
}

// Version is the version of the linked Xray-core, for the API's engine_version.
func Version() string {
	return core.Version()
}
