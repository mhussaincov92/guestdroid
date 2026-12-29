/*
 * libgdhost: host side of the guest system. Connects to gdsup's control socket, shows the guest
 * framebuffer in an ANativeWindow, forwards input events to the guest's evdev devices, and
 * plays the guest audio HAL's PCM stream with AAudio.
 */
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <poll.h>
#include <time.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>
#include <dlfcn.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <aaudio/AAudio.h>

#define TAG "GuestDroidHost"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

enum { CTL_FB_INFO = 1, CTL_FRAME = 2, CTL_INPUT = 10 };
struct ctl_msg { uint32_t kind, a, b, c, d; };
struct ctl_event { uint16_t type, code; int32_t value; };
struct ctl_input { uint32_t kind, device, count; struct ctl_event ev[64]; };

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static ANativeWindow *window;
static int window_configured;
static int sock = -1;
static char sock_path[108];
static int running;
static pthread_t thread;
static uint8_t *fb;
static uint32_t fb_w, fb_h, fb_stride, fb_size, fb_front;
static int32_t transform; /* ANATIVEWINDOW_TRANSFORM_*: the guest display's rotation undone */
static uint32_t crop_x, crop_y, crop_w, crop_h; /* the part of the panel shown (0 wide: all) */
static void *goldfish_library;
static int (*goldfish_prepare_fn)(int, int);
static int (*goldfish_attach_fn)(ANativeWindow *, int, int, int);
static void (*goldfish_detach_fn)(void);
static void (*goldfish_rotation_fn)(int);
static int (*goldfish_crop_fn)(int, int, int, int);
static int (*goldfish_stop_fn)(void);

static int load_goldfish_bridge_locked(void) {
    if (goldfish_library) return 1;

    void *handle = dlopen("libguestdroid_goldfish_host.so", RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        LOGI("Experimental Goldfish library unavailable: %s", dlerror());
        return 0;
    }

    goldfish_prepare_fn = (int (*)(int, int))dlsym(handle, "guestdroid_goldfish_prepare");
    goldfish_attach_fn = (int (*)(ANativeWindow *, int, int, int))dlsym(handle, "guestdroid_goldfish_attach");
    goldfish_detach_fn = (void (*)(void))dlsym(handle, "guestdroid_goldfish_detach");
    goldfish_rotation_fn = (void (*)(int))dlsym(handle, "guestdroid_goldfish_set_rotation");
    goldfish_crop_fn = (int (*)(int, int, int, int))dlsym(handle, "guestdroid_goldfish_set_crop");
    goldfish_stop_fn = (int (*)(void))dlsym(handle, "guestdroid_goldfish_stop");

    if (!goldfish_prepare_fn || !goldfish_attach_fn || !goldfish_detach_fn
            || !goldfish_rotation_fn || !goldfish_crop_fn || !goldfish_stop_fn) {
        LOGI("Experimental Goldfish library is missing a required lifecycle entry point");
        dlclose(handle);
        goldfish_prepare_fn = NULL;
        goldfish_attach_fn = NULL;
        goldfish_detach_fn = NULL;
        goldfish_rotation_fn = NULL;
        goldfish_crop_fn = NULL;
        goldfish_stop_fn = NULL;
        return 0;
    }

    // Keep the bridge loaded after the guest session stops; its renderer dispatch state
    // and thread-local destructors are process-wide and are not safe to unload/reload.
    goldfish_library = handle;
    return 1;
}

static int goldfish_prepare_locked(int width, int height) {
    return load_goldfish_bridge_locked() && goldfish_prepare_fn(width, height);
}

static int goldfish_attach_locked(ANativeWindow *target, int width, int height, int rotation) {
    return load_goldfish_bridge_locked() && goldfish_attach_fn(target, width, height, rotation);
}

static void goldfish_detach_locked(void) {
    if (goldfish_library && goldfish_detach_fn) goldfish_detach_fn();
}

static void goldfish_rotation_locked(int rotation) {
    if (goldfish_library && goldfish_rotation_fn) goldfish_rotation_fn(rotation);
}

static int goldfish_crop_locked(int x, int y, int width, int height) {
    return load_goldfish_bridge_locked() && goldfish_crop_fn(x, y, width, height);
}

static int goldfish_stop_locked(void) {
    return goldfish_library && goldfish_stop_fn ? goldfish_stop_fn() : 1;
}

static int goldfish_requested;
static int goldfish_server_ready;
static int goldfish_surface_active;
static int goldfish_width, goldfish_height, goldfish_rotation;


/*
 * Five-second rolling measurements of the software display path. These timings separate
 * waiting for an Android window buffer, copying pixels, and posting the buffer. They do not
 * measure the guest's own GLES renderer; they measure GuestDroid's host-side framebuffer path.
 */
static uint64_t perf_window_start_ns;
static uint64_t perf_frames;
static uint64_t perf_bytes;
static uint64_t perf_lock_ns;
static uint64_t perf_copy_ns;
static uint64_t perf_post_ns;
static uint64_t perf_lock_failures;

static uint64_t monotonic_ns(void) {
	struct timespec ts;
	if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
	return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static void report_display_perf(uint64_t now_ns) {
	if (!now_ns) return;
	if (!perf_window_start_ns) {
		perf_window_start_ns = now_ns;
		return;
	}
	uint64_t elapsed = now_ns - perf_window_start_ns;
	if (elapsed < 5000000000ULL) return;
	if (perf_frames) {
		double seconds = (double)elapsed / 1000000000.0;
		double fps = (double)perf_frames / seconds;
		double mib_per_second = (double)perf_bytes / (1024.0 * 1024.0) / seconds;
		double divisor = (double)perf_frames * 1000000.0;
		LOGI("display perf: %.1f posted frames/s, %.2f MiB/s copied, "
		     "average window-lock %.2f ms, copy %.2f ms, post %.2f ms, "
		     "%llu lock failures (%ux%u)",
		     fps, mib_per_second, (double)perf_lock_ns / divisor,
		     (double)perf_copy_ns / divisor, (double)perf_post_ns / divisor,
		     (unsigned long long)perf_lock_failures, fb_w, fb_h);
	} else {
		LOGI("display perf: no frames posted in the last %.1f seconds; %llu window-lock failures",
		     (double)elapsed / 1000000000.0, (unsigned long long)perf_lock_failures);
	}
	perf_window_start_ns = now_ns;
	perf_frames = 0;
	perf_bytes = 0;
	perf_lock_ns = 0;
	perf_copy_ns = 0;
	perf_post_ns = 0;
	perf_lock_failures = 0;
}

static void attach_goldfish_surface_locked(void) {
	if (!goldfish_requested || !goldfish_server_ready || !window || goldfish_surface_active) return;
	if (goldfish_attach_locked(window, goldfish_width, goldfish_height, goldfish_rotation)) {
		if (!goldfish_crop_locked(crop_x, crop_y, crop_w, crop_h)) {
			goldfish_detach_locked();
			LOGI("Goldfish crop update failed; retaining the software presenter");
			return;
		}
		goldfish_surface_active = 1;
		window_configured = 1;
		LOGI("Goldfish renderer now owns the guest display SurfaceView");
	}
}

static void draw_locked(void) {
	if (goldfish_surface_active) return;
	if (!window || !fb) return;
	uint32_t cx = crop_x, cy = crop_y, cw = crop_w, ch = crop_h;
	if (!cw || !ch || cx + cw > fb_w || cy + ch > fb_h) { cx = 0; cy = 0; cw = fb_w; ch = fb_h; }
	if (!window_configured) {
		ANativeWindow_setBuffersGeometry(window, (int32_t)cw, (int32_t)ch, WINDOW_FORMAT_RGBX_8888);
		ANativeWindow_setBuffersTransform(window, transform);
		window_configured = 1;
	}
	uint64_t draw_start_ns = monotonic_ns();
	ANativeWindow_Buffer buf;
	if (ANativeWindow_lock(window, &buf, NULL) < 0) {
		perf_lock_failures++;
		report_display_perf(monotonic_ns());
		return;
	}
	uint64_t locked_ns = monotonic_ns();
	const uint8_t *src = fb + (size_t)fb_front * fb_stride + (size_t)cy * fb_stride + (size_t)cx * 4;
	uint32_t rows = (uint32_t)buf.height < ch ? (uint32_t)buf.height : ch;
	uint32_t cols = (uint32_t)buf.width < cw ? (uint32_t)buf.width : cw;
	/*
	 * The normal full-frame case has matching row strides. One contiguous copy avoids
	 * thousands of small memcpy calls. Cropped or padded buffers retain the safe row path.
	 */
	if ((uint32_t)buf.stride == cols && fb_stride == (size_t)cols * 4) {
		memcpy(buf.bits, src, (size_t)rows * cols * 4);
	} else {
		for (uint32_t y = 0; y < rows; y++)
			memcpy((uint8_t *)buf.bits + (size_t)y * buf.stride * 4,
			       src + (size_t)y * fb_stride, (size_t)cols * 4);
	}
	uint64_t copied_ns = monotonic_ns();
	ANativeWindow_unlockAndPost(window);
	uint64_t posted_ns = monotonic_ns();
	perf_frames++;
	perf_bytes += (uint64_t)rows * cols * 4;
	perf_lock_ns += locked_ns - draw_start_ns;
	perf_copy_ns += copied_ns - locked_ns;
	perf_post_ns += posted_ns - copied_ns;
	report_display_perf(posted_ns);
}

static int recv_msg(int s, struct ctl_msg *m, int *fd) {
	char cbuf[CMSG_SPACE(sizeof(int))];
	struct iovec iov = { m, sizeof *m };
	struct msghdr h = { .msg_iov = &iov, .msg_iovlen = 1, .msg_control = cbuf, .msg_controllen = sizeof cbuf };
	ssize_t n = recvmsg(s, &h, MSG_CMSG_CLOEXEC);
	if (n <= 0) return -1;
	*fd = -1;
	struct cmsghdr *cm = CMSG_FIRSTHDR(&h);
	if (cm && cm->cmsg_type == SCM_RIGHTS) memcpy(fd, CMSG_DATA(cm), sizeof *fd);
	return 0;
}

static void *run(void *arg) {
	(void)arg;
	while (running) {
		int s = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
		struct sockaddr_un a = { .sun_family = AF_UNIX };
		strcpy(a.sun_path, sock_path);
		if (connect(s, (struct sockaddr *)&a, sizeof a) < 0) {
			close(s);
			usleep(300 * 1000);
			continue;
		}
		pthread_mutex_lock(&lock);
		sock = s;
		pthread_mutex_unlock(&lock);
		LOGI("connected to %s", sock_path);
		struct ctl_msg m;
		int fd;
		while (running && recv_msg(s, &m, &fd) == 0) {
			pthread_mutex_lock(&lock);
			if (m.kind == CTL_FB_INFO && fd >= 0) {
				if (fb) munmap(fb, fb_size);
				fb_w = m.a;
				fb_h = m.b;
				fb_stride = m.c;
				fb_size = m.d;
				fb = mmap(NULL, fb_size, PROT_READ, MAP_SHARED, fd, 0);
				if (fb == MAP_FAILED) fb = NULL;
				close(fd);
				window_configured = 0;
				LOGI("framebuffer %ux%u", fb_w, fb_h);
			} else if (m.kind == CTL_FRAME) {
				fb_front = m.a;
				draw_locked();
			}
			pthread_mutex_unlock(&lock);
		}
		pthread_mutex_lock(&lock);
		sock = -1;
		pthread_mutex_unlock(&lock);
		close(s);
	}
	return NULL;
}

JNIEXPORT void JNICALL
Java_io_github_aaron_1gh_guestdroid_Native_startDisplay(JNIEnv *env, jclass c, jstring path) {
	if (running) return;
	const char *p = (*env)->GetStringUTFChars(env, path, NULL);
	strncpy(sock_path, p, sizeof sock_path - 1);
	(*env)->ReleaseStringUTFChars(env, path, p);
	running = 1;
	pthread_create(&thread, NULL, run, NULL);
}

JNIEXPORT void JNICALL
Java_io_github_aaron_1gh_guestdroid_Native_setSurface(JNIEnv *env, jclass c, jobject surface) {
	pthread_mutex_lock(&lock);
	if (goldfish_surface_active) {
		goldfish_detach_locked();
		goldfish_surface_active = 0;
	}
	if (window) ANativeWindow_release(window);
	window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
	window_configured = 0;
	attach_goldfish_surface_locked();
	draw_locked();
	pthread_mutex_unlock(&lock);
}

/* The part of the panel the guest's logical display occupies (wm size): shown alone. */
JNIEXPORT void JNICALL
Java_io_github_aaron_1gh_guestdroid_Native_setCrop(JNIEnv *env, jclass c, jint x, jint y, jint w, jint h) {
	pthread_mutex_lock(&lock);
	crop_x = (uint32_t)x;
	crop_y = (uint32_t)y;
	crop_w = (uint32_t)w;
	crop_h = (uint32_t)h;
	window_configured = 0;
	if (goldfish_requested && goldfish_server_ready
			&& !goldfish_crop_locked(crop_x, crop_y, crop_w, crop_h)) {
		goldfish_surface_active = 0;
		LOGI("Goldfish could not recreate the cropped display surface");
	}
	draw_locked();
	pthread_mutex_unlock(&lock);
}

/* The guest display's rotation (0 to 3, as Surface.ROTATION_*): the framebuffer holds the guest's
 * content rotated by it, and is shown turned back. */
JNIEXPORT void JNICALL
Java_io_github_aaron_1gh_guestdroid_Native_setRotation(JNIEnv *env, jclass c, jint rotation) {
	static const int32_t t[4] = { 0, ANATIVEWINDOW_TRANSFORM_ROTATE_270, ANATIVEWINDOW_TRANSFORM_ROTATE_180,
	                              ANATIVEWINDOW_TRANSFORM_ROTATE_90 };
	pthread_mutex_lock(&lock);
	transform = t[rotation & 3];
	goldfish_rotation = rotation & 3;
	if (goldfish_surface_active) goldfish_rotation_locked(goldfish_rotation);
	window_configured = 0;
	draw_locked();
	pthread_mutex_unlock(&lock);
}

JNIEXPORT jboolean JNICALL
Java_io_github_aaron_1gh_guestdroid_Native_configureGoldfishRenderer(
		JNIEnv *env, jclass c, jboolean enabled, jint width, jint height) {
	pthread_mutex_lock(&lock);

	if (!enabled) {
		goldfish_requested = 0;
		if (goldfish_surface_active) {
			goldfish_detach_locked();
			goldfish_surface_active = 0;
		}
		if (goldfish_server_ready) goldfish_stop_locked();
		goldfish_server_ready = 0;
		goldfish_width = 0;
		goldfish_height = 0;
		window_configured = 0;
		draw_locked();
		pthread_mutex_unlock(&lock);
		return JNI_TRUE;
	}

	if (!window || width <= 0 || height <= 0) {
		LOGI("Goldfish renderer not enabled: a live SurfaceView and valid guest size are required");
		pthread_mutex_unlock(&lock);
		return JNI_FALSE;
	}

	if (goldfish_surface_active) {
		goldfish_detach_locked();
		goldfish_surface_active = 0;
	}
	if (goldfish_server_ready) {
		goldfish_stop_locked();
		goldfish_server_ready = 0;
	}

	goldfish_requested = 1;
	goldfish_width = width;
	goldfish_height = height;
	if (!goldfish_prepare_locked(goldfish_width, goldfish_height)) {
		goldfish_requested = 0;
		goldfish_width = 0;
		goldfish_height = 0;
		pthread_mutex_unlock(&lock);
		return JNI_FALSE;
	}
	goldfish_server_ready = 1;
	attach_goldfish_surface_locked();
	if (!goldfish_surface_active) {
		goldfish_stop_locked();
		goldfish_server_ready = 0;
		goldfish_requested = 0;
		goldfish_width = 0;
		goldfish_height = 0;
		pthread_mutex_unlock(&lock);
		return JNI_FALSE;
	}

	pthread_mutex_unlock(&lock);
	return JNI_TRUE;
}

JNIEXPORT jintArray JNICALL
Java_io_github_aaron_1gh_guestdroid_Native_displaySize(JNIEnv *env, jclass c) {
	jint v[2];
	pthread_mutex_lock(&lock);
	v[0] = (jint)fb_w;
	v[1] = (jint)fb_h;
	pthread_mutex_unlock(&lock);
	jintArray r = (*env)->NewIntArray(env, 2);
	(*env)->SetIntArrayRegion(env, r, 0, 2, v);
	return r;
}

/* events: (type, code, value) triples. */
JNIEXPORT void JNICALL
Java_io_github_aaron_1gh_guestdroid_Native_sendInput(JNIEnv *env, jclass c, jint device, jintArray events) {
	jsize n = (*env)->GetArrayLength(env, events) / 3;
	if (n <= 0 || n > 64) return;
	jint *e = (*env)->GetIntArrayElements(env, events, NULL);
	struct ctl_input in;
	memset(&in, 0, sizeof in);
	in.kind = CTL_INPUT;
	in.device = (uint32_t)device;
	in.count = (uint32_t)n;
	for (jsize i = 0; i < n; i++) {
		in.ev[i].type = (uint16_t)e[i * 3];
		in.ev[i].code = (uint16_t)e[i * 3 + 1];
		in.ev[i].value = e[i * 3 + 2];
	}
	(*env)->ReleaseIntArrayElements(env, events, e, JNI_ABORT);
	pthread_mutex_lock(&lock);
	if (sock >= 0) send(sock, &in, offsetof(struct ctl_input, ev) + (size_t)n * sizeof in.ev[0], MSG_NOSIGNAL);
	pthread_mutex_unlock(&lock);
}

/* ---- host USB devices for the guest (gdsup: CTL_USB_ADD with the usbfs descriptor, CTL_USB_REMOVE) ---- */

struct ctl_usb { uint32_t kind; char path[252]; };

static int usb_send(uint32_t kind, JNIEnv *env, jstring path, int fd) {
	struct ctl_usb m;
	memset(&m, 0, sizeof m);
	m.kind = kind;
	const char *p = (*env)->GetStringUTFChars(env, path, NULL);
	strncpy(m.path, p, sizeof m.path - 1);
	(*env)->ReleaseStringUTFChars(env, path, p);
	struct iovec iov = { &m, sizeof m };
	char cbuf[CMSG_SPACE(sizeof(int))];
	struct msghdr h = { .msg_iov = &iov, .msg_iovlen = 1 };
	if (fd >= 0) {
		memset(cbuf, 0, sizeof cbuf);
		h.msg_control = cbuf;
		h.msg_controllen = sizeof cbuf;
		struct cmsghdr *c = CMSG_FIRSTHDR(&h);
		c->cmsg_level = SOL_SOCKET;
		c->cmsg_type = SCM_RIGHTS;
		c->cmsg_len = CMSG_LEN(sizeof(int));
		memcpy(CMSG_DATA(c), &fd, sizeof fd);
	}
	pthread_mutex_lock(&lock);
	int r = sock >= 0 ? (int)sendmsg(sock, &h, MSG_NOSIGNAL) : -1;
	pthread_mutex_unlock(&lock);
	return r < 0 ? -1 : 0;
}

JNIEXPORT jboolean JNICALL
Java_io_github_aaron_1gh_guestdroid_Native_usbAttach(JNIEnv *env, jclass c, jstring path, jint fd) {
	return usb_send(20 /* CTL_USB_ADD */, env, path, fd) == 0;
}

JNIEXPORT void JNICALL
Java_io_github_aaron_1gh_guestdroid_Native_usbDetach(JNIEnv *env, jclass c, jstring path) {
	usb_send(21 /* CTL_USB_REMOVE */, env, path, -1);
}

/* ---- audio: the guest HAL connects, sends a header, then PCM ---- */

struct gd_audio_header { uint32_t magic, rate, channels, bits; };

static char audio_path[108];

/* Opens a host stream. A session ID keeps AAudio off the MMAP path: a shared MMAP stream that
 * underruns (the guest quiet) has its read position run ahead of the write position, and later
 * writes land behind it, unheard or garbled. */
static AAudioStream *open_stream(aaudio_direction_t dir, struct gd_audio_header h) {
	AAudioStreamBuilder *b;
	if (AAudio_createStreamBuilder(&b) != AAUDIO_OK) return NULL;
	AAudioStreamBuilder_setDirection(b, dir);
	AAudioStreamBuilder_setSampleRate(b, (int32_t)h.rate);
	AAudioStreamBuilder_setChannelCount(b, (int32_t)h.channels);
	AAudioStreamBuilder_setFormat(b, AAUDIO_FORMAT_PCM_I16);
	AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
	AAudioStreamBuilder_setSessionId(b, AAUDIO_SESSION_ID_ALLOCATE);
	if (dir == AAUDIO_DIRECTION_OUTPUT) AAudioStreamBuilder_setUsage(b, AAUDIO_USAGE_MEDIA);
	AAudioStream *st = NULL;
	aaudio_result_t r = AAudioStreamBuilder_openStream(b, &st);
	AAudioStreamBuilder_delete(b);
	if (r != AAUDIO_OK) {
		LOGI("AAudio open (%s): %s", dir == AAUDIO_DIRECTION_OUTPUT ? "output" : "input",
				AAudio_convertResultToText(r));
		return NULL;
	}
	if ((r = AAudioStream_requestStart(st)) != AAUDIO_OK) {
		LOGI("AAudio start: %s", AAudio_convertResultToText(r));
		AAudioStream_close(st);
		return NULL;
	}
	return st;
}

static void close_stream(AAudioStream *st) {
	if (!st) return;
	AAudioStream_requestStop(st);
	AAudioStream_close(st);
}

static int64_t now_ns(void) {
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static void play_client(int c, struct gd_audio_header h) {
	AAudioStream *st = open_stream(AAUDIO_DIRECTION_OUTPUT, h);
	if (!st) return;
	LOGI("guest audio: %u Hz, %u channels", h.rate, h.channels);
	size_t frame = h.channels * 2;
	uint8_t buf[960 * 4];
	size_t have = 0;
	/* While the guest is quiet, the stream is kept fed with silence (one burst ahead at most), so
	 * the host's output path (speaker amplifier, Bluetooth) stays open and the start of the next
	 * sound is not lost; after a minute of quiet it is left to idle. */
	/* Testing: with a file audio-dump.pcm beside the audio socket, the PCM received is appended to it. */
	char dump_path[128];
	snprintf(dump_path, sizeof dump_path, "%.*s/audio-dump.pcm",
			(int)(strrchr(audio_path, '/') ? strrchr(audio_path, '/') - audio_path : 0), audio_path);
	int dump = open(dump_path, O_WRONLY | O_APPEND | O_CLOEXEC);
	static const uint8_t silence[8192];
	int32_t sframes = (int32_t)(sizeof silence / frame);
	int64_t quiet_since = 0, failed_at = 0;
	for (;;) {
		struct pollfd pfd = { c, POLLIN, 0 };
		int pr = poll(&pfd, 1, 10);
		if (pr < 0 && errno == EINTR) continue;
		if (!st && now_ns() - failed_at > 1000000000LL) {
			/* Reopened after an error (output device change, audio server restart). */
			if (!(st = open_stream(AAUDIO_DIRECTION_OUTPUT, h))) failed_at = now_ns();
			else LOGI("guest audio stream reopened");
		}
		if (pr == 0) {
			int64_t now = now_ns();
			if (!quiet_since) quiet_since = now;
			if (st && now - quiet_since < 60000000000LL) {
				int32_t burst = AAudioStream_getFramesPerBurst(st);
				if (burst <= 0 || burst > sframes) burst = sframes;
				int64_t queued = AAudioStream_getFramesWritten(st) - AAudioStream_getFramesRead(st);
				if (queued < burst) AAudioStream_write(st, silence, burst, 0);
			}
			continue;
		}
		quiet_since = 0;
		ssize_t n = recv(c, buf + have, sizeof buf - have, 0);
		if (n <= 0) break;
		if (dump >= 0 && write(dump, buf + have, (size_t)n) < 0) { close(dump); dump = -1; }
		have += (size_t)n;
		size_t frames = have / frame;
		if (!frames) continue;
		size_t done = 0;
		while (st && done < frames) {
			aaudio_result_t w = AAudioStream_write(st, buf + done * frame, (int32_t)(frames - done), 1000000000LL);
			if (w < 0) {
				LOGI("guest audio write: %s", AAudio_convertResultToText(w));
				close_stream(st);
				st = NULL;
				failed_at = now_ns();
				break;
			}
			if (w == 0) break; /* timed out: dropped */
			done += (size_t)w;
		}
		size_t used = frames * frame;
		memmove(buf, buf + used, have - used);
		have -= used;
	}
	close_stream(st);
	if (dump >= 0) close(dump);
	LOGI("guest audio stream closed");
}

/* Capture ('GDI1'): records with AAudio (RECORD_AUDIO) and sends the PCM until the guest
 * closes the connection (its stream in standby). */
static void capture_client(int c, struct gd_audio_header h) {
	AAudioStream *st = open_stream(AAUDIO_DIRECTION_INPUT, h);
	if (!st) return;
	LOGI("guest capture: %u Hz, %u channels", h.rate, h.channels);
	size_t frame = h.channels * 2;
	uint8_t buf[960 * 4];
	for (;;) {
		aaudio_result_t n = AAudioStream_read(st, buf, (int32_t)(sizeof buf / frame), 1000000000LL);
		if (n < 0) break;
		if (n == 0) continue;
		if (send(c, buf, (size_t)n * frame, MSG_NOSIGNAL) < 0) break;
	}
	close_stream(st);
	LOGI("guest capture closed");
}

static void *audio_client(void *arg) {
	int c = (int)(intptr_t)arg;
	struct gd_audio_header h;
	if (recv(c, &h, sizeof h, MSG_WAITALL) == sizeof h && h.bits == 16 && h.channels >= 1 && h.channels <= 2) {
		if (h.magic == 0x31414447) play_client(c, h);           /* 'GDA1' */
		else if (h.magic == 0x31494447) capture_client(c, h);   /* 'GDI1' */
	}
	close(c);
	return NULL;
}

static void *audio_server(void *arg) {
	(void)arg;
	int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
	struct sockaddr_un a = { .sun_family = AF_UNIX };
	strcpy(a.sun_path, audio_path);
	unlink(audio_path);
	if (s < 0 || bind(s, (struct sockaddr *)&a, sizeof a) < 0 || listen(s, 4) < 0) {
		LOGI("audio socket %s: %s", audio_path, strerror(errno));
		return NULL;
	}
	for (;;) {
		int c = accept4(s, NULL, NULL, SOCK_CLOEXEC);
		if (c < 0) {
			if (errno == EINTR) continue;
			break;
		}
		int rcv = 960 * 4 * 2;
		setsockopt(c, SOL_SOCKET, SO_RCVBUF, &rcv, sizeof rcv);
		pthread_t t;
		if (pthread_create(&t, NULL, audio_client, (void *)(intptr_t)c) == 0) pthread_detach(t);
		else close(c);
	}
	return NULL;
}

JNIEXPORT void JNICALL
Java_io_github_aaron_1gh_guestdroid_Native_startAudio(JNIEnv *env, jclass c, jstring path) {
	static int started;
	if (started) return;
	started = 1;
	const char *p = (*env)->GetStringUTFChars(env, path, NULL);
	strncpy(audio_path, p, sizeof audio_path - 1);
	(*env)->ReleaseStringUTFChars(env, path, p);
	pthread_t t;
	pthread_create(&t, NULL, audio_server, NULL);
	pthread_detach(t);
}

/* ---- system image extraction (ext4.c) ---- */

#include "ext4.h"

static struct ext4_progress extract_progress;

JNIEXPORT jstring JNICALL
Java_io_github_aaron_1gh_guestdroid_Native_extractExt4(JNIEnv *env, jclass c, jstring image, jlong offset, jstring dest) {
	const char *img = (*env)->GetStringUTFChars(env, image, NULL);
	const char *dst = (*env)->GetStringUTFChars(env, dest, NULL);
	char err[256] = "";
	memset((void *)&extract_progress, 0, sizeof extract_progress);
	int r = ext4_extract(img, (uint64_t)offset, dst, &extract_progress, err, sizeof err);
	(*env)->ReleaseStringUTFChars(env, image, img);
	(*env)->ReleaseStringUTFChars(env, dest, dst);
	return r == 0 ? NULL : (*env)->NewStringUTF(env, err[0] ? err : "extraction failed");
}

JNIEXPORT jlong JNICALL
Java_io_github_aaron_1gh_guestdroid_Native_extractedBytes(JNIEnv *env, jclass c) {
	return (jlong)extract_progress.bytes;
}

JNIEXPORT void JNICALL
Java_io_github_aaron_1gh_guestdroid_Native_cancelExtract(JNIEnv *env, jclass c) {
	extract_progress.cancel = 1;
}
