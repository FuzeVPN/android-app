/* SPDX-License-Identifier: Apache-2.0
 *
 * Exports of the stealth engine (package stealth) for
 * com.fuzevpn.android.stealth.XrayNative; jni.c holds the JNI functions and
 * the callback to XrayNative.protectSocket.
 */

package main

// #include <android/log.h>
// extern int fuzevpnXrayProtect(int fd);
import "C"

import (
	"golang.zx2c4.com/wireguard/android/stealth"
)

func init() {
	stealth.Protect = func(fd uintptr) bool {
		return C.fuzevpnXrayProtect(C.int(fd)) != 0
	}
	// Fixed codes only: Xray's own text contains addresses.
	stealth.Report = func(code string) {
		C.__android_log_write(C.ANDROID_LOG_WARN, cstring("FuzeVPN/Stealth"), cstring(code))
	}
}

//export xrayVersion
func xrayVersion() *C.char {
	return C.CString(stealth.Version())
}

//export xrayStart
func xrayStart(config string) int32 {
	return stealth.Start([]byte(config))
}

//export xrayLocalPort
func xrayLocalPort(handle int32) int32 {
	return stealth.LocalPort(handle)
}

//export xrayDownlinkPackets
func xrayDownlinkPackets(handle int32) int64 {
	return stealth.DownlinkPackets(handle)
}

//export xraySwitch
func xraySwitch(handle int32, server string) int32 {
	return stealth.Switch(handle, []byte(server))
}

//export xrayStop
func xrayStop(handle int32) {
	stealth.Stop(handle)
}

//export xrayStopAll
func xrayStopAll() {
	stealth.StopAll()
}
