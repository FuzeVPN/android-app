/* SPDX-License-Identifier: Apache-2.0
 *
 * Copyright © 2017-2022 Jason A. Donenfeld <Jason@zx2c4.com>. All Rights Reserved.
 * FuzeVPN adaptation of amneziawg-android/tunnel v3.1.20260814.
 */

package main

// #cgo LDFLAGS: -llog
// #include <android/log.h>
import "C"

import (
	"math"
	"net"
	"runtime"
	"runtime/debug"
	"strings"
	"sync"
	"unsafe"

	awgtun "github.com/amnezia-vpn/amneziawg-go/v3/tun"
	"golang.org/x/sys/unix"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/ipc"
	"golang.zx2c4.com/wireguard/tun"
)

func cstring(s string) *C.char {
	b, err := unix.BytePtrFromString(s)
	if err != nil {
		b := [1]C.char{}
		return &b[0]
	}
	return (*C.char)(unsafe.Pointer(b))
}

// Never format a peer, endpoint, configuration or system error for logcat.
// The engine can report per-packet failures concurrently. Emit each fixed
// category only once for this device, including for unknown upstream formats.
func wireGuardLogger(report func(string)) *device.Logger {
	var seen sync.Map
	return &device.Logger{
		Verbosef: device.DiscardLogf,
		Errorf: func(format string, _ ...any) {
			code := "wg_engine_error"
			switch format {
			case "CreateUnmonitoredTUNFromFD: %v":
				code = "wg_tun_open"
			case "IpcSet: %v":
				code = "wg_config"
			case "UAPIOpen: %v", "UAPIListen: %v":
				code = "wg_uapi"
			case "Unable to bring up device: %v", "Unable to find empty handle":
				code = "wg_start"
			case "Unable to update bind: %v", "Bind close failed: %v":
				code = "wg_bind"
			case "Failed to write packets to TUN device: %v", "Failed to read packet from TUN device: %v":
				code = "wg_tun_io"
			case "%v - Failed to send data packets: %v":
				code = "wg_send"
			case "%v - Failed to send handshake initiation: %v", "%v - Failed to send handshake response: %v",
				"%v - Failed to derive keypair: %v":
				code = "wg_handshake"
			}
			if _, duplicate := seen.LoadOrStore(code, true); !duplicate {
				report(code)
			}
		},
	}
}

type TunnelHandle struct {
	device interface {
		Close()
		IpcSet(string) error
		IpcGet() (string, error)
	}
	sockets conn.PeekLookAtSocketFd
	uapi    net.Listener
}

var (
	tunnelMu      sync.RWMutex
	tunnelHandles = make(map[int32]TunnelHandle)
	nextHandle    int32
)

func (h TunnelHandle) close() {
	if h.uapi != nil {
		h.uapi.Close()
	}
	h.device.Close()
}

func registerTunnel(handle TunnelHandle) int32 {
	tunnelMu.Lock()
	if nextHandle == math.MaxInt32 {
		tunnelMu.Unlock()
		handle.close()
		return -1
	}
	// Never recycle a stale handle between engines or sessions.
	id := nextHandle
	nextHandle++
	tunnelHandles[id] = handle
	tunnelMu.Unlock()
	return id
}

// openTun hands the interface descriptor, which GoBackend detached, over to create. From then on
// create's os.File owns it, even if create fails because Android has withdrawn the interface:
// closing the number here as well would later close whatever file or socket had received it.
func openTun[D any](fd int, create func(int) (D, string, error)) (D, string, error) {
	if err := unix.SetNonblock(fd, true); err != nil {
		unix.Close(fd)
		var none D
		return none, "", err
	}
	opened, name, err := create(fd)
	if err != nil {
		// Nothing refers to that os.File any more: collect it now, so that a failed start does not
		// keep the interface until some later collection.
		runtime.GC()
	}
	return opened, name, err
}

//export awgTurnOn
func awgTurnOn(interfaceName string, tunFd int32, settings string) int32 {
	t, _, err := openTun(int(tunFd), awgtun.CreateUnmonitoredTUNFromFD)
	if err != nil {
		return -1
	}
	dev := startAmnezia(t, settings)
	if dev == nil {
		return -1
	}
	return registerTunnel(TunnelHandle{device: dev, sockets: dev.sockets})
}

//export wgTurnOn
func wgTurnOn(interfaceName string, tunFd int32, settings string) int32 {
	logger := wireGuardLogger(func(code string) {
		C.__android_log_write(C.ANDROID_LOG_ERROR, cstring("FuzeVPN/WireGuard"), cstring(code))
	})

	tun, name, err := openTun(int(tunFd), tun.CreateUnmonitoredTUNFromFD)
	if err != nil {
		logger.Errorf("CreateUnmonitoredTUNFromFD: %v", err)
		return -1
	}

	device := device.NewDevice(tun, conn.NewStdNetBind(), logger)

	err = device.IpcSet(settings)
	if err != nil {
		device.Close()
		logger.Errorf("IpcSet: %v", err)
		return -1
	}
	device.DisableSomeRoamingForBrokenMobileSemantics()

	var uapi net.Listener

	uapiFile, err := ipc.UAPIOpen(name)
	if err != nil {
		logger.Errorf("UAPIOpen: %v", err)
	} else {
		uapi, err = ipc.UAPIListen(name, uapiFile)
		if err != nil {
			uapiFile.Close()
			logger.Errorf("UAPIListen: %v", err)
		} else {
			go func() {
				for {
					conn, err := uapi.Accept()
					if err != nil {
						return
					}
					go device.IpcHandle(conn)
				}
			}()
		}
	}

	sockets, _ := device.Bind().(conn.PeekLookAtSocketFd)
	handle := TunnelHandle{device: device, sockets: sockets, uapi: uapi}
	err = device.Up()
	if err != nil {
		logger.Errorf("Unable to bring up device: %v", err)
		handle.close()
		return -1
	}
	return registerTunnel(handle)
}

//export wgTurnOff
func wgTurnOff(tunnelHandle int32) {
	tunnelMu.Lock()
	handle, ok := tunnelHandles[tunnelHandle]
	delete(tunnelHandles, tunnelHandle)
	tunnelMu.Unlock()
	if ok {
		handle.close()
	}
}

//export wgSetConfig
func wgSetConfig(tunnelHandle int32, settings string) int32 {
	tunnelMu.RLock()
	defer tunnelMu.RUnlock()
	handle, ok := tunnelHandles[tunnelHandle]
	if !ok {
		return -1
	}
	// Callers install only peer UAPI fields here. In particular, a repeated
	// listen_port would force BindUpdate and replace Android-protected sockets.
	if !isPeerOnlyConfig(settings) {
		return -1
	}
	if err := handle.device.IpcSet(settings); err != nil {
		return -1
	}
	return 0
}

func isPeerOnlyConfig(settings string) bool {
	for _, line := range strings.Split(settings, "\n") {
		if strings.HasPrefix(line, "private_key=") ||
			strings.HasPrefix(line, "listen_port=") ||
			strings.HasPrefix(line, "fwmark=") {
			return false
		}
	}
	return true
}

//export wgGetSocketV4
func wgGetSocketV4(tunnelHandle int32) int32 {
	tunnelMu.RLock()
	defer tunnelMu.RUnlock()
	handle, ok := tunnelHandles[tunnelHandle]
	if !ok {
		return -1
	}
	bind := handle.sockets
	if bind == nil {
		return -1
	}
	fd, err := bind.PeekLookAtSocketFd4()
	if err != nil {
		return -1
	}
	return int32(fd)
}

//export wgGetSocketV6
func wgGetSocketV6(tunnelHandle int32) int32 {
	tunnelMu.RLock()
	defer tunnelMu.RUnlock()
	handle, ok := tunnelHandles[tunnelHandle]
	if !ok {
		return -1
	}
	bind := handle.sockets
	if bind == nil {
		return -1
	}
	fd, err := bind.PeekLookAtSocketFd6()
	if err != nil {
		return -1
	}
	return int32(fd)
}

//export wgGetConfig
func wgGetConfig(tunnelHandle int32) *C.char {
	tunnelMu.RLock()
	defer tunnelMu.RUnlock()
	handle, ok := tunnelHandles[tunnelHandle]
	if !ok {
		return nil
	}
	settings, err := handle.device.IpcGet()
	if err != nil {
		return nil
	}
	return C.CString(settings)
}

//export wgVersion
func wgVersion() *C.char {
	info, ok := debug.ReadBuildInfo()
	if !ok {
		return C.CString("unknown")
	}
	for _, dep := range info.Deps {
		if dep.Path == "golang.zx2c4.com/wireguard" {
			parts := strings.Split(dep.Version, "-")
			if len(parts) == 3 && len(parts[2]) == 12 {
				return C.CString(parts[2][:7])
			}
			return C.CString(dep.Version)
		}
	}
	return C.CString("unknown")
}

func main() {}
