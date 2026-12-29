package io.github.aaron_gh.guestdroid;

/** Host-JVM tests for exact EGL/GLES extension matching; no Android SDK or JUnit required. */
public final class GpuExtensionCheckTest {
    private GpuExtensionCheckTest() {
    }

    public static void main(String[] args) {
        check(GpuExtensionCheck.hasExtension("GL_OES_EGL_image GL_EXT_texture_filter_anisotropic",
                "GL_OES_EGL_image"), "first extension was not found");
        check(GpuExtensionCheck.hasExtension("GL_EXT_a  GL_OES_EGL_image\tGL_EXT_b",
                "GL_OES_EGL_image"), "whitespace-separated extension was not found");
        check(GpuExtensionCheck.hasExtension("GL_EXT_a GL_OES_EGL_image",
                "GL_OES_EGL_image"), "last extension was not found");
        check(!GpuExtensionCheck.hasExtension("GL_OES_EGL_image_extra",
                "GL_OES_EGL_image"), "extension prefix was incorrectly accepted");
        check(!GpuExtensionCheck.hasExtension("prefix_GL_OES_EGL_image",
                "GL_OES_EGL_image"), "extension suffix was incorrectly accepted");
        check(!GpuExtensionCheck.hasExtension("gl_oes_egl_image",
                "GL_OES_EGL_image"), "extension matching was not case-sensitive");
        check(!GpuExtensionCheck.hasExtension(null, "GL_OES_EGL_image"),
                "null extension list was accepted");
        check(!GpuExtensionCheck.hasExtension("GL_OES_EGL_image", null),
                "null extension name was accepted");
        check(!GpuExtensionCheck.hasExtension("GL_OES_EGL_image", ""),
                "empty extension name was accepted");
        check(!GpuExtensionCheck.hasExtension("GL_OES_EGL_image", "GL_OES EGL_image"),
                "extension name containing whitespace was accepted");
        System.out.println("GpuExtensionCheck: 10 tests passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
