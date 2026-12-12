/* SPDX-License-Identifier: Apache-2.0
 *
 * Copyright © 2017-2021 Jason A. Donenfeld <Jason@zx2c4.com>. All Rights Reserved.
 * FuzeVPN adaptation of amneziawg-android/tunnel v3.1.20260814.
 */

#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <unistd.h>
#include <string.h>

struct go_string { const char *str; long n; };
extern int awgTurnOn(struct go_string ifname, int tun_fd, struct go_string settings);
extern int wgTurnOn(struct go_string ifname, int tun_fd, struct go_string settings);
extern void wgTurnOff(int handle);
extern int wgSetConfig(int handle, struct go_string settings);
extern int wgGetSocketV4(int handle);
extern int wgGetSocketV6(int handle);
extern char *wgGetConfig(int handle);
extern char *wgVersion();
extern char *xrayVersion();
extern int xrayStart(struct go_string config);
extern int xrayLocalPort(int handle);
extern long long xrayDownlinkPackets(int handle);
extern int xraySwitch(int handle, struct go_string server);
extern void xrayStop(int handle);
extern void xrayStopAll();

JNIEXPORT jint JNICALL Java_com_wireguard_android_backend_GoBackend_wgTurnOn(JNIEnv *env, jclass c, jstring ifname, jint tun_fd, jstring settings)
{
	const char *ifname_str = (*env)->GetStringUTFChars(env, ifname, 0);
	size_t ifname_len = (*env)->GetStringUTFLength(env, ifname);
	const char *settings_str = (*env)->GetStringUTFChars(env, settings, 0);
	size_t settings_len = (*env)->GetStringUTFLength(env, settings);
	int ret = wgTurnOn((struct go_string){
		.str = ifname_str,
		.n = ifname_len
	}, tun_fd, (struct go_string){
		.str = settings_str,
		.n = settings_len
	});
	(*env)->ReleaseStringUTFChars(env, ifname, ifname_str);
	(*env)->ReleaseStringUTFChars(env, settings, settings_str);
	return ret;
}

JNIEXPORT jint JNICALL Java_com_wireguard_android_backend_GoBackend_awgTurnOn(JNIEnv *env, jclass c, jstring ifname, jint tun_fd, jstring settings)
{
	const char *ifname_str = NULL, *settings_str = NULL;
	int ret = -1;
	if (ifname && settings)
		ifname_str = (*env)->GetStringUTFChars(env, ifname, NULL);
	if (ifname_str)
		settings_str = (*env)->GetStringUTFChars(env, settings, NULL);
	if (settings_str) {
		ret = awgTurnOn((struct go_string){
			.str = ifname_str,
			.n = (*env)->GetStringUTFLength(env, ifname)
		}, tun_fd, (struct go_string){
			.str = settings_str,
			.n = (*env)->GetStringUTFLength(env, settings)
		});
		(*env)->ReleaseStringUTFChars(env, settings, settings_str);
	} else {
		/* Java detached this descriptor but Go has not taken ownership. */
		close(tun_fd);
	}
	if (ifname_str)
		(*env)->ReleaseStringUTFChars(env, ifname, ifname_str);
	return ret;
}

JNIEXPORT void JNICALL Java_com_wireguard_android_backend_GoBackend_wgTurnOff(JNIEnv *env, jclass c, jint handle)
{
	wgTurnOff(handle);
}

JNIEXPORT jint JNICALL Java_com_wireguard_android_backend_GoBackend_wgSetConfig(JNIEnv *env, jclass c, jint handle, jstring settings)
{
	const char *settings_str = (*env)->GetStringUTFChars(env, settings, 0);
	size_t settings_len = (*env)->GetStringUTFLength(env, settings);
	int ret = wgSetConfig(handle, (struct go_string){
		.str = settings_str,
		.n = settings_len
	});
	(*env)->ReleaseStringUTFChars(env, settings, settings_str);
	return ret;
}

JNIEXPORT jint JNICALL Java_com_wireguard_android_backend_GoBackend_wgGetSocketV4(JNIEnv *env, jclass c, jint handle)
{
	return wgGetSocketV4(handle);
}

JNIEXPORT jint JNICALL Java_com_wireguard_android_backend_GoBackend_wgGetSocketV6(JNIEnv *env, jclass c, jint handle)
{
	return wgGetSocketV6(handle);
}

JNIEXPORT jstring JNICALL Java_com_wireguard_android_backend_GoBackend_wgGetConfig(JNIEnv *env, jclass c, jint handle)
{
	jstring ret;
	char *config = wgGetConfig(handle);
	if (!config)
		return NULL;
	ret = (*env)->NewStringUTF(env, config);
	free(config);
	return ret;
}

JNIEXPORT jstring JNICALL Java_com_wireguard_android_backend_GoBackend_wgVersion(JNIEnv *env, jclass c)
{
	jstring ret;
	char *version = wgVersion();
	if (!version)
		return NULL;
	ret = (*env)->NewStringUTF(env, version);
	free(version);
	return ret;
}

/* Stealth engine: com.fuzevpn.android.stealth.XrayNative (static natives). Go
 * calls fuzevpnXrayProtect for each socket Xray opens, on threads of its own. */
static pthread_mutex_t xray_lock = PTHREAD_MUTEX_INITIALIZER;
static JavaVM *xray_vm;
static jclass xray_class;
static jmethodID xray_protect_socket;

/* Remembers, before the engine opens any socket, how to call
 * XrayNative.protectSocket(int): the VM, the class received and the method. */
static int xray_bind_protect(JNIEnv *env, jclass c)
{
	int ready;

	pthread_mutex_lock(&xray_lock);
	if (!xray_class) {
		JavaVM *vm = NULL;
		jmethodID method = NULL;
		jclass global = NULL;

		if ((*env)->GetJavaVM(env, &vm) == JNI_OK && vm)
			method = (*env)->GetStaticMethodID(env, c, "protectSocket", "(I)Z");
		if ((*env)->ExceptionCheck(env)) {
			(*env)->ExceptionClear(env);
			method = NULL;
		}
		if (method)
			global = (*env)->NewGlobalRef(env, c);
		if (global) {
			xray_vm = vm;
			xray_protect_socket = method;
			xray_class = global;
		}
	}
	ready = xray_class != NULL;
	pthread_mutex_unlock(&xray_lock);
	return ready;
}

/* VpnService.protect through XrayNative.protectSocket: 1 once protected, 0
 * otherwise, including when Java throws. Attaches only an unattached thread,
 * and detaches only the threads it attached. */
int fuzevpnXrayProtect(int fd)
{
	JavaVM *vm;
	jclass c;
	jmethodID method;
	JNIEnv *env = NULL;
	jboolean protected;
	int attached = 0;
	jint status;

	if (fd < 0)
		return 0;
	pthread_mutex_lock(&xray_lock);
	vm = xray_vm;
	c = xray_class;
	method = xray_protect_socket;
	pthread_mutex_unlock(&xray_lock);
	if (!vm || !c || !method)
		return 0;
	status = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6);
	if (status == JNI_EDETACHED) {
		if ((*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK || !env)
			return 0;
		attached = 1;
	} else if (status != JNI_OK || !env) {
		return 0;
	}
	protected = (*env)->CallStaticBooleanMethod(env, c, method, (jint)fd);
	if ((*env)->ExceptionCheck(env)) {
		(*env)->ExceptionClear(env);
		protected = JNI_FALSE;
	}
	if (attached)
		(*vm)->DetachCurrentThread(vm);
	return protected == JNI_TRUE;
}

JNIEXPORT jstring JNICALL Java_com_fuzevpn_android_stealth_XrayNative_xrayVersion(JNIEnv *env, jclass c)
{
	jstring ret;
	char *version = xrayVersion();
	if (!version)
		return NULL;
	ret = (*env)->NewStringUTF(env, version);
	free(version);
	return ret;
}

JNIEXPORT jint JNICALL Java_com_fuzevpn_android_stealth_XrayNative_xrayStart(JNIEnv *env, jclass c, jstring config)
{
	const char *config_str;
	size_t config_len;
	int ret;

	if (!xray_bind_protect(env, c))
		return -4;
	if (!config)
		return -1;
	config_str = (*env)->GetStringUTFChars(env, config, 0);
	if (!config_str)
		return -1;
	config_len = (*env)->GetStringUTFLength(env, config);
	ret = xrayStart((struct go_string){
		.str = config_str,
		.n = config_len
	});
	(*env)->ReleaseStringUTFChars(env, config, config_str);
	return ret;
}

JNIEXPORT jint JNICALL Java_com_fuzevpn_android_stealth_XrayNative_xrayLocalPort(JNIEnv *env, jclass c, jint handle)
{
	return xrayLocalPort(handle);
}

/* Datagrams handed to WireGuard since xrayStart or the last xraySwitch; -6
 * for an unknown handle. */
JNIEXPORT jlong JNICALL Java_com_fuzevpn_android_stealth_XrayNative_xrayDownlinkPackets(JNIEnv *env, jclass c, jint handle)
{
	return xrayDownlinkPackets(handle);
}

JNIEXPORT jint JNICALL Java_com_fuzevpn_android_stealth_XrayNative_xraySwitch(JNIEnv *env, jclass c, jint handle, jstring server)
{
	const char *server_str;
	size_t server_len;
	int ret;

	if (!server)
		return -1;
	server_str = (*env)->GetStringUTFChars(env, server, 0);
	if (!server_str)
		return -1;
	server_len = (*env)->GetStringUTFLength(env, server);
	ret = xraySwitch(handle, (struct go_string){
		.str = server_str,
		.n = server_len
	});
	(*env)->ReleaseStringUTFChars(env, server, server_str);
	return ret;
}

JNIEXPORT void JNICALL Java_com_fuzevpn_android_stealth_XrayNative_xrayStop(JNIEnv *env, jclass c, jint handle)
{
	xrayStop(handle);
}

JNIEXPORT void JNICALL Java_com_fuzevpn_android_stealth_XrayNative_xrayStopAll(JNIEnv *env, jclass c)
{
	xrayStopAll();
}
