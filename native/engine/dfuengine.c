/*
 * dfuengine: JNI bridge between the Android app and idevicerestore/usbmuxd/libirecovery.
 *
 * - The patched libusb can't open /dev/bus/usb on Android. Instead we tell it which devices
 *   exist (attached/detached) and give it a callback that asks Java for a fresh fd for every
 *   open (UsbManager.openDevice).
 * - usbmuxd runs as a thread in this process, listening on a private UNIX socket.
 * - stdout/stderr are redirected to a pipe and every line is forwarded to Java as a log line.
 */
#include <jni.h>
#include <android/log.h>
#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <libirecovery.h>
#include "idevicerestore.h"

#define TAG "dfuengine"

typedef int (*libusb_android_open_cb)(uint8_t busnum, uint8_t devaddr, void *user_data);
extern void libusb_android_set_open_callback(libusb_android_open_cb cb, void *user_data);
extern int libusb_android_device_attached(uint8_t busnum, uint8_t devaddr);
extern void libusb_android_device_detached(uint8_t busnum, uint8_t devaddr);
extern int usbmuxd_main(int argc, char *argv[]);

static JavaVM *g_vm;
static jclass g_engine;            /* app.dfumac.Engine (global ref) */
static jmethodID g_open_fd;        /* static int openUsbFd(int bus, int addr) */
static jmethodID g_on_log;         /* static void onLog(String) */
static jmethodID g_on_progress;    /* static void onProgress(int step, double progress) */
static pthread_key_t g_detach_key;
static pthread_mutex_t g_usb_lock = PTHREAD_MUTEX_INITIALIZER;  /* irecv query vs restore */
static int g_initialized;

/* Native threads (libusb, usbmuxd, libirecovery) that call into Java attach to the JVM and
 * detach automatically when they exit; otherwise ART aborts the process. */
static void detach_thread(void *unused)
{
	(void)unused;
	(*g_vm)->DetachCurrentThread(g_vm);
}

static JNIEnv *get_env(void)
{
	JNIEnv *env = NULL;
	if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK)
		return env;
	if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK)
		return NULL;
	pthread_setspecific(g_detach_key, (void *)1);
	return env;
}

static void clear_exception(JNIEnv *env)
{
	if ((*env)->ExceptionCheck(env)) {
		(*env)->ExceptionDescribe(env);
		(*env)->ExceptionClear(env);
	}
}

static int open_usb_fd(uint8_t busnum, uint8_t devaddr, void *user_data)
{
	(void)user_data;
	JNIEnv *env = get_env();
	if (!env)
		return -1;
	jint fd = (*env)->CallStaticIntMethod(env, g_engine, g_open_fd, (jint)busnum, (jint)devaddr);
	clear_exception(env);
	return fd;
}

static void send_log(const char *line)
{
	JNIEnv *env = get_env();
	if (!env)
		return;
	/* NewStringUTF requires valid modified UTF-8; replace control and non-ASCII bytes */
	size_t n = strlen(line);
	char *clean = malloc(n + 1);
	if (!clean)
		return;
	size_t j = 0;
	for (size_t i = 0; i < n; i++) {
		unsigned char c = (unsigned char)line[i];
		clean[j++] = (c < 0x20 && c != '\t') || c >= 0x80 ? '?' : (char)c;
	}
	clean[j] = '\0';
	jstring s = (*env)->NewStringUTF(env, clean);
	free(clean);
	if (!s)
		return;
	(*env)->CallStaticVoidMethod(env, g_engine, g_on_log, s);
	clear_exception(env);
	(*env)->DeleteLocalRef(env, s);
}

/* Reads the process's stdout+stderr line by line (\n or \r) and forwards it to Java */
static void *log_reader(void *arg)
{
	int fd = (int)(intptr_t)arg;
	char buf[4096], line[2048];
	size_t len = 0;
	ssize_t n;
	while ((n = read(fd, buf, sizeof(buf))) > 0) {
		for (ssize_t i = 0; i < n; i++) {
			char c = buf[i];
			if (c == '\n' || c == '\r' || len == sizeof(line) - 1) {
				if (len > 0) {
					line[len] = '\0';
					send_log(line);
					__android_log_print(ANDROID_LOG_INFO, TAG, "%s", line);
				}
				len = 0;
				if (c == '\n' || c == '\r')
					continue;
			}
			line[len++] = c;
		}
	}
	return NULL;
}

static char g_sock_arg[512];
static void *usbmuxd_thread(void *arg)
{
	(void)arg;
	char *argv[] = { "usbmuxd", "-f", "-v", "-S", g_sock_arg, "-P", "NONE", NULL };
	int r = usbmuxd_main(7, argv);
	fprintf(stderr, "usbmuxd exited (code %d)\n", r);
	return NULL;
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved)
{
	(void)reserved;
	g_vm = vm;
	pthread_key_create(&g_detach_key, detach_thread);
	return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL
Java_app_dfumac_Engine_nativeInit(JNIEnv *env, jclass cls, jstring jfiles, jstring jcache)
{
	if (g_initialized)
		return;
	g_initialized = 1;

	g_engine = (*env)->NewGlobalRef(env, cls);
	g_open_fd = (*env)->GetStaticMethodID(env, cls, "openUsbFd", "(II)I");
	g_on_log = (*env)->GetStaticMethodID(env, cls, "onLog", "(Ljava/lang/String;)V");
	g_on_progress = (*env)->GetStaticMethodID(env, cls, "onProgress", "(ID)V");

	const char *files = (*env)->GetStringUTFChars(env, jfiles, NULL);
	const char *cache = (*env)->GetStringUTFChars(env, jcache, NULL);
	char tmp[600];

	snprintf(g_sock_arg, sizeof(g_sock_arg), "%s/usbmuxd.sock", files);
	snprintf(tmp, sizeof(tmp), "UNIX:%s", g_sock_arg);
	setenv("USBMUXD_SOCKET_ADDRESS", tmp, 1);
	snprintf(tmp, sizeof(tmp), "%s/cacert.pem", files);
	setenv("SSL_CERT_FILE", tmp, 1);
	setenv("HOME", files, 1);
	setenv("TMPDIR", cache, 1);

	(*env)->ReleaseStringUTFChars(env, jfiles, files);
	(*env)->ReleaseStringUTFChars(env, jcache, cache);

	/* stdout and stderr -> pipe -> Java */
	int fds[2];
	if (pipe(fds) == 0) {
		setvbuf(stdout, NULL, _IONBF, 0);
		setvbuf(stderr, NULL, _IONBF, 0);
		dup2(fds[1], STDOUT_FILENO);
		dup2(fds[1], STDERR_FILENO);
		close(fds[1]);
		pthread_t t;
		pthread_create(&t, NULL, log_reader, (void *)(intptr_t)fds[0]);
		pthread_detach(t);
	}

	libusb_android_set_open_callback(open_usb_fd, NULL);

	pthread_t t;
	pthread_create(&t, NULL, usbmuxd_thread, NULL);
	pthread_detach(t);
}

JNIEXPORT jint JNICALL
Java_app_dfumac_Engine_nativeDeviceAttached(JNIEnv *env, jclass cls, jint bus, jint addr)
{
	(void)env; (void)cls;
	return libusb_android_device_attached((uint8_t)bus, (uint8_t)addr);
}

JNIEXPORT void JNICALL
Java_app_dfumac_Engine_nativeDeviceDetached(JNIEnv *env, jclass cls, jint bus, jint addr)
{
	(void)env; (void)cls;
	libusb_android_device_detached((uint8_t)bus, (uint8_t)addr);
}

static const char *mode_name(int mode)
{
	switch (mode) {
	case IRECV_K_DFU_MODE: case IRECV_K_PORT_DFU_MODE: return "DFU";
	case IRECV_K_WTF_MODE: return "WTF";
	case IRECV_K_RECOVERY_MODE_1: case IRECV_K_RECOVERY_MODE_2:
	case IRECV_K_RECOVERY_MODE_3: case IRECV_K_RECOVERY_MODE_4: return "Recovery";
	default: return "Unknown";
	}
}

static void json_str(char *out, size_t cap, const char *key, const char *val, int comma)
{
	size_t len = strlen(out);
	snprintf(out + len, cap - len, "%s\"%s\":\"", comma ? "," : "", key);
	len = strlen(out);
	for (; val && *val && len < cap - 8; val++) {
		unsigned char c = (unsigned char)*val;
		if (c == '"' || c == '\\') { out[len++] = '\\'; out[len++] = (char)c; }
		else if (c >= 0x20 && c < 0x80) out[len++] = (char)c;
	}
	out[len++] = '"';
	out[len] = '\0';
}

/* Equivalent of `irecovery -q`: JSON with the info of the Mac in DFU/recovery, or null */
JNIEXPORT jstring JNICALL
Java_app_dfumac_Engine_nativeQueryDevice(JNIEnv *env, jclass cls)
{
	(void)cls;
	if (pthread_mutex_trylock(&g_usb_lock) != 0)
		return NULL;  /* a restore is using the USB device */

	irecv_client_t client = NULL;
	jstring result = NULL;
	if (irecv_open_with_ecid(&client, 0) == IRECV_E_SUCCESS) {
		const struct irecv_device_info *info = irecv_get_device_info(client);
		irecv_device_t dev = NULL;
		int mode = 0;
		irecv_get_mode(client, &mode);
		irecv_devices_get_device_by_client(client, &dev);

		char json[2048] = "{";
		char tmp[64];
		json_str(json, sizeof(json), "MODE", mode_name(mode), 0);
		if (dev) {
			json_str(json, sizeof(json), "PRODUCT", dev->product_type, 1);
			json_str(json, sizeof(json), "MODEL", dev->hardware_model, 1);
			json_str(json, sizeof(json), "NAME", dev->display_name, 1);
		}
		if (info) {
			snprintf(tmp, sizeof(tmp), "0x%04x", info->cpid);
			json_str(json, sizeof(json), "CPID", tmp, 1);
			snprintf(tmp, sizeof(tmp), "0x%016llX", (unsigned long long)info->ecid);
			json_str(json, sizeof(json), "ECID", tmp, 1);
			if (info->srnm)
				json_str(json, sizeof(json), "SRNM", info->srnm, 1);
		}
		strncat(json, "}", sizeof(json) - strlen(json) - 1);
		result = (*env)->NewStringUTF(env, json);
		irecv_close(client);
	}
	pthread_mutex_unlock(&g_usb_lock);
	return result;
}

static void progress_cb(int step, double progress, void *userdata)
{
	(void)userdata;
	JNIEnv *env = get_env();
	if (!env)
		return;
	(*env)->CallStaticVoidMethod(env, g_engine, g_on_progress, (jint)step, (jdouble)progress);
	clear_exception(env);
}

/* Blocks until done. Returns 0 on success.
 * dryRun: reads the Mac over USB, checks the IPSW and requests Apple's signature (TSS), but
 * exits before sending anything to the Mac (idevicerestore -t). */
JNIEXPORT jint JNICALL
Java_app_dfumac_Engine_nativeRestore(JNIEnv *env, jclass cls, jstring jipsw, jstring jcache, jboolean erase,
	jboolean dryRun)
{
	(void)cls;
	pthread_mutex_lock(&g_usb_lock);

	const char *ipsw = (*env)->GetStringUTFChars(env, jipsw, NULL);
	const char *cache = (*env)->GetStringUTFChars(env, jcache, NULL);

	struct idevicerestore_client_t *client = idevicerestore_client_new();
	int r = -1;
	if (client) {
		idevicerestore_set_flags(client, (erase ? FLAG_ERASE : 0) | (dryRun ? FLAG_SHSHONLY : 0));
		idevicerestore_set_ipsw(client, ipsw);
		idevicerestore_set_cache_path(client, cache);
		idevicerestore_set_progress_callback(client, progress_cb, NULL);
		r = idevicerestore_start(client);
		idevicerestore_client_free(client);
	} else {
		fprintf(stderr, "Could not create the idevicerestore client\n");
	}

	(*env)->ReleaseStringUTFChars(env, jipsw, ipsw);
	(*env)->ReleaseStringUTFChars(env, jcache, cache);
	pthread_mutex_unlock(&g_usb_lock);
	return r;
}
