#include "NativeSubWindow.h"

#include <android/native_window.h>
#include <EGL/egl.h>

extern "C" EGLNativeWindowType createSubWindow(
        FBNativeWindowType window,
        EGLNativeDisplayType *display_out,
        int /*x*/,
        int /*y*/,
        int width,
        int height) {
    if (window == nullptr || display_out == nullptr || width <= 0 || height <= 0) {
        return static_cast<EGLNativeWindowType>(nullptr);
    }

    // The renderer owns a reference until destroySubWindow is called.
    ANativeWindow_acquire(window);

    // Keep the SurfaceView's current pixel format (format=0), but use the
    // dimensions reported by Android for this surface generation.
    if (ANativeWindow_setBuffersGeometry(window, width, height, 0) != 0) {
        ANativeWindow_release(window);
        return static_cast<EGLNativeWindowType>(nullptr);
    }

    *display_out = EGL_DEFAULT_DISPLAY;
    return reinterpret_cast<EGLNativeWindowType>(window);
}

extern "C" void destroySubWindow(
        EGLNativeDisplayType /*display*/,
        EGLNativeWindowType native_window) {
    if (native_window != nullptr) {
        ANativeWindow_release(reinterpret_cast<ANativeWindow *>(native_window));
    }
}
