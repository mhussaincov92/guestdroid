package io.github.aaron_gh.guestdroid;

/** JNI bindings of libgdhost (app/jni/gdhost.c). */
final class Native {
    static {
        System.loadLibrary("gdhost");
    }

    private Native() {
    }

    /** Connects to gdsup's control socket (retrying) for the display and input. */
    static native void startDisplay(String controlSocket);

    static native void setSurface(Object surface);

    /**
     * Starts or stops the experimental in-process Goldfish renderer. Enabling succeeds only
     * when the Android EGL/GLES server and the current GuestView Surface are ready.
     */
    static native boolean configureGoldfishRenderer(boolean enabled, int framebufferWidth, int framebufferHeight);

    /** Guest display width and height in pixels; zeros before the guest framebuffer exists. */
    static native int[] displaySize();

    /** The guest display's rotation (Surface.ROTATION_*), undone when the framebuffer is shown. */
    static native void setRotation(int rotation);

    /** Shows only this part of the guest panel (where the guest's logical display is); 0 wide: all. */
    static native void setCrop(int x, int y, int w, int h);

    /** Passes a host USB device to the guest: PLACEHOLDER (host path of its guest node) and its usbfs descriptor. */
    static native boolean usbAttach(String placeholder, int fd);

    static native void usbDetach(String placeholder);

    /** Sends (type, code, value) evdev event triples to guest input device {@code device}. */
    static native void sendInput(int device, int[] events);

    /** Listens for the guest audio HAL at {@code socket} and plays its stream. */
    static native void startAudio(String socket);

    /** Unpacks the ext4 filesystem at byte {@code offset} of {@code image} into {@code dest}; null, or an error message. */
    static native String extractExt4(String image, long offset, String dest);

    /** File data written so far by the running {@link #extractExt4}. */
    static native long extractedBytes();

    static native void cancelExtract();
}
