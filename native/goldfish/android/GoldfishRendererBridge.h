#pragma once

#include <android/native_window.h>

#ifdef __cplusplus
extern "C" {
#endif

// Starts the in-process loopback renderer and binds a supplied SurfaceView window.
// The bridge owns a separate ANativeWindow reference through its subwindow adapter.
int guestdroid_goldfish_prepare(int framebuffer_width, int framebuffer_height);
int guestdroid_goldfish_attach(ANativeWindow *window, int framebuffer_width,
                               int framebuffer_height, int rotation);
void guestdroid_goldfish_detach(void);
void guestdroid_goldfish_set_rotation(int rotation);
void guestdroid_goldfish_set_crop(int x, int y, int width, int height);
int guestdroid_goldfish_stop(void);

#ifdef __cplusplus
}
#endif
