#include "GoldfishRendererBridge.h"

#include "libOpenglRender/render_api.h"

#include <android/log.h>
#include <algorithm>
#include <mutex>

namespace {

constexpr int kGoldfishPort = 22468;
constexpr const char *kTag = "GuestDroidGoldfish";

std::mutex g_mutex;
bool g_library_ready = false;
bool g_server_ready = false;
bool g_surface_attached = false;
ANativeWindow *g_window = nullptr;  // One reference held while GuestView owns the current surface.
int g_framebuffer_width = 0;
int g_framebuffer_height = 0;
int g_crop_x = 0;
int g_crop_y = 0;
int g_crop_width = 0;   // Zero means the complete framebuffer.
int g_crop_height = 0;  // Zero means the complete framebuffer.
int g_rotation = 0;

float rotation_degrees(int rotation) {
    static const float angles[4] = {0.0f, 270.0f, 180.0f, 90.0f};
    return angles[rotation & 3];
}

void normalise_crop_locked() {
    if (g_framebuffer_width <= 0 || g_framebuffer_height <= 0
            || g_crop_width <= 0 || g_crop_height <= 0
            || g_crop_x < 0 || g_crop_y < 0
            || g_crop_x >= g_framebuffer_width
            || g_crop_y >= g_framebuffer_height) {
        g_crop_x = 0;
        g_crop_y = 0;
        g_crop_width = g_framebuffer_width;
        g_crop_height = g_framebuffer_height;
        return;
    }

    g_crop_width = std::min(g_crop_width, g_framebuffer_width - g_crop_x);
    g_crop_height = std::min(g_crop_height, g_framebuffer_height - g_crop_y);
}

void detach_subwindow_locked(bool release_window) {
    if (g_surface_attached) {
        destroyOpenGLSubwindow();
        g_surface_attached = false;
    }
    if (release_window && g_window != nullptr) {
        ANativeWindow_release(g_window);
        g_window = nullptr;
    }
}

bool attach_subwindow_locked() {
    if (!g_server_ready || g_window == nullptr) return false;
    normalise_crop_locked();
    setOpenGLDisplayCrop(g_crop_x, g_crop_y, g_crop_width, g_crop_height);

    const bool attached = createOpenGLSubwindow(
        g_window, 0, 0, g_crop_width, g_crop_height,
        rotation_degrees(g_rotation));
    g_surface_attached = attached;
    if (!attached) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "Could not attach GuestView ANativeWindow (%dx%d)",
                            g_crop_width, g_crop_height);
        return false;
    }

    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "GuestView ANativeWindow attached at %dx%d, crop %d,%d %dx%d",
                        g_framebuffer_width, g_framebuffer_height,
                        g_crop_x, g_crop_y, g_crop_width, g_crop_height);
    return true;
}

bool prepare_locked(int width, int height) {
    if (width <= 0 || height <= 0 || width > 8192 || height > 8192) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "Refusing invalid framebuffer size %dx%d", width, height);
        return false;
    }

    if (g_server_ready) {
        return width == g_framebuffer_width && height == g_framebuffer_height;
    }

    if (!g_library_ready) {
        if (!initLibrary()) {
            __android_log_print(ANDROID_LOG_ERROR, kTag,
                                "Could not initialise Android EGL/GLES dispatch");
            return false;
        }
        g_library_ready = true;
    }

    if (!initOpenGLRenderer(width, height, kGoldfishPort)) {
        __android_log_print(ANDROID_LOG_ERROR, kTag,
                            "Could not start the loopback renderer on port %d",
                            kGoldfishPort);
        return false;
    }

    g_framebuffer_width = width;
    g_framebuffer_height = height;
    g_crop_x = 0;
    g_crop_y = 0;
    g_crop_width = width;
    g_crop_height = height;
    g_server_ready = true;
    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "Renderer server ready for %dx%d guest framebuffer",
                        width, height);
    return true;
}

}  // namespace

extern "C" int guestdroid_goldfish_prepare(int framebuffer_width,
                                           int framebuffer_height) {
    std::lock_guard<std::mutex> guard(g_mutex);
    return prepare_locked(framebuffer_width, framebuffer_height) ? 1 : 0;
}

extern "C" int guestdroid_goldfish_attach(ANativeWindow *window,
                                          int framebuffer_width,
                                          int framebuffer_height,
                                          int rotation) {
    if (window == nullptr) return 0;

    std::lock_guard<std::mutex> guard(g_mutex);
    if (!prepare_locked(framebuffer_width, framebuffer_height)) return 0;

    if (g_window != window) {
        detach_subwindow_locked(true);
        ANativeWindow_acquire(window);
        g_window = window;
    } else {
        detach_subwindow_locked(false);
    }

    g_rotation = rotation & 3;
    return attach_subwindow_locked() ? 1 : 0;
}

extern "C" void guestdroid_goldfish_detach(void) {
    std::lock_guard<std::mutex> guard(g_mutex);
    detach_subwindow_locked(true);
}

extern "C" void guestdroid_goldfish_set_rotation(int rotation) {
    std::lock_guard<std::mutex> guard(g_mutex);
    g_rotation = rotation & 3;
    if (g_server_ready && g_surface_attached) {
        setOpenGLDisplayRotation(rotation_degrees(g_rotation));
    }
}

extern "C" int guestdroid_goldfish_set_crop(int x, int y, int width, int height) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (!g_server_ready) return 1;

    g_crop_x = x;
    g_crop_y = y;
    g_crop_width = width;
    g_crop_height = height;
    normalise_crop_locked();
    setOpenGLDisplayCrop(g_crop_x, g_crop_y, g_crop_width, g_crop_height);

    if (g_surface_attached) {
        detach_subwindow_locked(false);
        return attach_subwindow_locked() ? 1 : 0;
    }
    return 1;
}

extern "C" int guestdroid_goldfish_stop(void) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (!g_server_ready) {
        detach_subwindow_locked(true);
        return 1;
    }

    detach_subwindow_locked(true);
    const bool stopped = stopOpenGLRenderer();
    if (stopped) {
        g_server_ready = false;
        g_framebuffer_width = 0;
        g_framebuffer_height = 0;
        g_crop_x = 0;
        g_crop_y = 0;
        g_crop_width = 0;
        g_crop_height = 0;
        g_rotation = 0;
    }

    __android_log_print(stopped ? ANDROID_LOG_INFO : ANDROID_LOG_WARN,
                        kTag, "Renderer shutdown %s",
                        stopped ? "completed" : "reported failure");
    return stopped ? 1 : 0;
}
