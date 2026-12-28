package io.github.aaron_gh.guestdroid;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;

/**
 * Checks whether the host Android app can create an EGL/GLES context.
 * This is a host-driver diagnostic, not a guest renderer or an acceleration switch.
 */
final class HostGpuProbe {
    static final class Result {
        final boolean available;
        final boolean hardwareRenderer;
        final String vendor;
        final String renderer;
        final String version;
        final String error;

        private Result(boolean available, boolean hardwareRenderer, String vendor,
                String renderer, String version, String error) {
            this.available = available;
            this.hardwareRenderer = hardwareRenderer;
            this.vendor = vendor;
            this.renderer = renderer;
            this.version = version;
            this.error = error;
        }

        static Result failed(String message) {
            return new Result(false, false, "", "", "", message);
        }
    }

    private HostGpuProbe() {
    }

    static Result probe() {
        EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == null || display == EGL14.EGL_NO_DISPLAY) {
            return Result.failed("eglGetDisplay failed (EGL error 0x"
                    + Integer.toHexString(EGL14.eglGetError()) + ").");
        }

        int[] eglVersion = new int[2];
        if (!EGL14.eglInitialize(display, eglVersion, 0, eglVersion, 1)) {
            return Result.failed("eglInitialize failed (EGL error 0x"
                    + Integer.toHexString(EGL14.eglGetError()) + ").");
        }

        EGLContext context = EGL14.EGL_NO_CONTEXT;
        EGLSurface surface = EGL14.EGL_NO_SURFACE;
        try {
            int[] configAttributes = {
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            if (!EGL14.eglChooseConfig(display, configAttributes, 0, configs, 0, 1, count, 0)
                    || count[0] == 0) {
                return Result.failed("No OpenGL ES 2 pbuffer configuration is available (EGL error 0x"
                        + Integer.toHexString(EGL14.eglGetError()) + ").");
            }

            int[] contextAttributes = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                    contextAttributes, 0);
            if (context == null || context == EGL14.EGL_NO_CONTEXT) {
                return Result.failed("eglCreateContext failed (EGL error 0x"
                        + Integer.toHexString(EGL14.eglGetError()) + ").");
            }

            int[] surfaceAttributes = { EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE };
            surface = EGL14.eglCreatePbufferSurface(display, configs[0], surfaceAttributes, 0);
            if (surface == null || surface == EGL14.EGL_NO_SURFACE) {
                return Result.failed("eglCreatePbufferSurface failed (EGL error 0x"
                        + Integer.toHexString(EGL14.eglGetError()) + ").");
            }
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                return Result.failed("eglMakeCurrent failed (EGL error 0x"
                        + Integer.toHexString(EGL14.eglGetError()) + ").");
            }

            String vendor = GLES20.glGetString(GLES20.GL_VENDOR);
            String renderer = GLES20.glGetString(GLES20.GL_RENDERER);
            String version = GLES20.glGetString(GLES20.GL_VERSION);
            if (vendor == null || renderer == null || version == null) {
                return Result.failed("The host driver returned an incomplete OpenGL ES description.");
            }
            String name = renderer.toLowerCase(java.util.Locale.ROOT);
            boolean software = name.contains("swiftshader") || name.contains("llvmpipe")
                    || name.contains("softpipe") || name.contains("software rasterizer")
                    || name.contains("angle (software)");
            return new Result(true, !software, vendor, renderer, version, "");
        } catch (RuntimeException e) {
            return Result.failed(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()));
        } finally {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
            if (surface != null && surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface);
            if (context != null && context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
            EGL14.eglTerminate(display);
        }
    }
}
