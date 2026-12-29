package io.github.aaron_gh.guestdroid;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES10;
import android.opengl.GLES20;

/**
 * Checks host EGL/GLES access and the EGL/GLES capabilities required by the
 * current Goldfish libOpenglRender framebuffer initialisation path.
 *
 * This is a read-only host-driver diagnostic, not a guest renderer or an
 * acceleration switch. Passing these checks is necessary, not sufficient,
 * for a working guest-to-host renderer bridge.
 */
final class HostGpuProbe {
    static final class Result {
        final boolean available;
        final boolean hardwareRenderer;
        final boolean goldfishHostRequirementsMet;
        final String vendor;
        final String renderer;
        final String version;
        final String missingGoldfishRequirements;
        final String error;

        private Result(boolean available, boolean hardwareRenderer,
                boolean goldfishHostRequirementsMet, String vendor, String renderer,
                String version, String missingGoldfishRequirements, String error) {
            this.available = available;
            this.hardwareRenderer = hardwareRenderer;
            this.goldfishHostRequirementsMet = goldfishHostRequirementsMet;
            this.vendor = vendor;
            this.renderer = renderer;
            this.version = version;
            this.missingGoldfishRequirements = missingGoldfishRequirements;
            this.error = error;
        }

        static Result failed(String message) {
            return new Result(false, false, false, "", "", "", "", message);
        }
    }

    private static final class ContextResources {
        final EGLContext context;
        final EGLSurface surface;

        ContextResources(EGLContext context, EGLSurface surface) {
            this.context = context;
            this.surface = surface;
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

        ContextResources es2 = null;
        ContextResources es1 = null;
        try {
            String eglExtensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS);

            EGLConfig es2Config = chooseConfig(display, EGL14.EGL_OPENGL_ES2_BIT);
            if (es2Config == null) {
                return Result.failed("No EGL config supports both window and pbuffer surfaces with GLES 2.");
            }
            es2 = createContext(display, es2Config, 2);
            if (es2 == null) {
                return Result.failed("Could not create a GLES 2 context on a window-and-pbuffer EGL config (EGL error 0x"
                        + Integer.toHexString(EGL14.eglGetError()) + ").");
            }

            String vendor = GLES20.glGetString(GLES20.GL_VENDOR);
            String renderer = GLES20.glGetString(GLES20.GL_RENDERER);
            String version = GLES20.glGetString(GLES20.GL_VERSION);
            String es2Extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS);
            releaseContext(display, es2);
            es2 = null;

            if (vendor == null || renderer == null || version == null) {
                return Result.failed("The host GLES 2 driver returned an incomplete renderer description.");
            }

            StringBuilder missing = new StringBuilder();
            EGLConfig es1Config = chooseConfig(display, 0);
            if (es1Config == null) {
                appendMissing(missing, "no window-and-pbuffer EGL config for GLES 1");
            } else {
                es1 = createContext(display, es1Config, 1);
                if (es1 == null) {
                    appendMissing(missing, "GLES 1 context could not be created");
                } else {
                    String es1Extensions = GLES10.glGetString(GLES10.GL_EXTENSIONS);
                    if (!GpuExtensionCheck.hasExtension(es1Extensions, "GL_OES_EGL_image")) {
                        appendMissing(missing, "GLES 1 GL_OES_EGL_image");
                    }
                }
            }

            if (!GpuExtensionCheck.hasExtension(eglExtensions, "EGL_KHR_gl_texture_2D_image")) {
                appendMissing(missing, "EGL_KHR_gl_texture_2D_image");
            }
            if (!GpuExtensionCheck.hasExtension(es2Extensions, "GL_OES_EGL_image")) {
                appendMissing(missing, "GLES 2 GL_OES_EGL_image");
            }

            String name = renderer.toLowerCase(java.util.Locale.ROOT);
            boolean software = name.contains("swiftshader") || name.contains("llvmpipe")
                    || name.contains("softpipe") || name.contains("software rasterizer")
                    || name.contains("angle (software)");
            return new Result(true, !software, missing.length() == 0,
                    vendor, renderer, version, missing.toString(), "");
        } catch (RuntimeException e) {
            return Result.failed(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()));
        } finally {
            if (es1 != null) releaseContext(display, es1);
            if (es2 != null) releaseContext(display, es2);
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
            EGL14.eglTerminate(display);
        }
    }

    private static EGLConfig chooseConfig(EGLDisplay display, int renderableType) {
        int[] attributes;
        if (renderableType == EGL14.EGL_OPENGL_ES2_BIT) {
            attributes = new int[] {
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE
            };
        } else {
            // Match FrameBuffer::initialize(): its GLES 1 base config requires window and
            // pbuffer support plus RGB channels, but does not request RENDERABLE_TYPE.
            attributes = new int[] {
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RED_SIZE, 1,
                    EGL14.EGL_GREEN_SIZE, 1,
                    EGL14.EGL_BLUE_SIZE, 1,
                    EGL14.EGL_NONE
            };
        }

        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0)
                || count[0] == 0) {
            return null;
        }
        return configs[0];
    }

    private static ContextResources createContext(EGLDisplay display, EGLConfig config, int version) {
        int[] contextAttributes = {
                EGL14.EGL_CONTEXT_CLIENT_VERSION, version,
                EGL14.EGL_NONE
        };
        EGLContext context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                contextAttributes, 0);
        if (context == null || context == EGL14.EGL_NO_CONTEXT) return null;

        int[] surfaceAttributes = {
                EGL14.EGL_WIDTH, 1,
                EGL14.EGL_HEIGHT, 1,
                EGL14.EGL_NONE
        };
        EGLSurface surface = EGL14.eglCreatePbufferSurface(display, config, surfaceAttributes, 0);
        if (surface == null || surface == EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroyContext(display, context);
            return null;
        }
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            EGL14.eglDestroySurface(display, surface);
            EGL14.eglDestroyContext(display, context);
            return null;
        }
        return new ContextResources(context, surface);
    }

    private static void releaseContext(EGLDisplay display, ContextResources resources) {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(display, resources.surface);
        EGL14.eglDestroyContext(display, resources.context);
    }

    private static void appendMissing(StringBuilder missing, String requirement) {
        if (missing.length() > 0) missing.append(", ");
        missing.append(requirement);
    }
}
