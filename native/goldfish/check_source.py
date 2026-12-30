#!/usr/bin/env python3
"""Verify the patched AOSP Goldfish guest and host use one protocol and private sockets."""
from pathlib import Path
import sys

root = Path(sys.argv[1])
repo_root = Path(__file__).resolve().parents[2]
gdhost = (repo_root / "app/jni/gdhost.c").read_text()
native_java = (repo_root / "app/java/io/github/aaron_gh/guestdroid/Native.java").read_text()
goldfish_settings = (repo_root / "app/java/io/github/aaron_gh/guestdroid/GoldfishRenderer.java").read_text()
display_settings = (repo_root / "app/java/io/github/aaron_gh/guestdroid/DisplaySettingsActivity.java").read_text()
guest_service = (repo_root / "app/java/io/github/aaron_gh/guestdroid/GuestService.java").read_text()
prepare_rootfs = (repo_root / "tools/prepare-rootfs.sh").read_text()
goldfish_rootfs_helper = (repo_root / "tools/configure-goldfish-rootfs.sh").read_text()
apk_build = (repo_root / "tools/build-apk.sh").read_text()
emulator_smoke = (repo_root / "tests/run-goldfish-emulator-smoke.sh").read_text()
android_host_compat_smoke = (repo_root / "tests/run-android-host-compat-smoke.sh").read_text()
emulator_workflow = (repo_root / ".github/workflows/android-build.yml").read_text()
main_activity = (repo_root / "app/java/io/github/aaron_gh/guestdroid/MainActivity.java").read_text()
compatibility_doc = (repo_root / "docs/ANDROID_COMPATIBILITY.md").read_text()
guest_codec_build = (repo_root / "native/goldfish/build-codecs.sh").read_text()
host_renderer_build = (repo_root / "native/goldfish/build-host-renderer.sh").read_text()
goldfish_bridge = (repo_root / "native/goldfish/android/GoldfishRendererBridge.cpp").read_text()
client = (root / "tools/emulator/opengl/system/OpenglSystemCommon/HostConnection.cpp").read_text()
server = (root / "tools/emulator/opengl/host/libs/libOpenglRender/RenderServer.cpp").read_text()
stream_h = (root / "tools/emulator/opengl/shared/OpenglCodecCommon/TcpStream.h").read_text()
stream_cpp = (root / "tools/emulator/opengl/shared/OpenglCodecCommon/TcpStream.cpp").read_text()
thread_h = (root / "tools/emulator/opengl/system/OpenglSystemCommon/ThreadInfo.h").read_text()
thread_cpp = (root / "tools/emulator/opengl/system/OpenglSystemCommon/ThreadInfo.cpp").read_text()
shared_h = (root / "tools/emulator/opengl/shared/OpenglCodecCommon/GLSharedGroup.h").read_text()
shared_cpp = (root / "tools/emulator/opengl/shared/OpenglCodecCommon/GLSharedGroup.cpp").read_text()

emugen_main = (root / "tools/emulator/opengl/host/tools/emugen/main.cpp").read_text()
host_connection = (root / "tools/emulator/opengl/system/OpenglSystemCommon/HostConnection.cpp").read_text()
platform_types = (root / "tools/emulator/opengl/host/include/libOpenglRender/render_api_platform_types.h").read_text()
renderer_thread_info = (root / "tools/emulator/opengl/host/libs/libOpenglRender/ThreadInfo.cpp").read_text()
os_thread_unix = (root / "tools/emulator/opengl/shared/OpenglOsUtils/osThreadUnix.cpp").read_text()
renderer_api = (root / "tools/emulator/opengl/host/libs/libOpenglRender/render_api.cpp").read_text()
renderer_server = (root / "tools/emulator/opengl/host/libs/libOpenglRender/RenderServer.cpp").read_text()
renderer_server_header = (root / "tools/emulator/opengl/host/libs/libOpenglRender/RenderServer.h").read_text()
renderer_thread = (root / "tools/emulator/opengl/host/libs/libOpenglRender/RenderThread.cpp").read_text()
renderer_thread_header = (root / "tools/emulator/opengl/host/libs/libOpenglRender/RenderThread.h").read_text()
renderer_egl_dispatch = (root / "tools/emulator/opengl/host/libs/libOpenglRender/EGLDispatch.cpp").read_text()
renderer_gles1_dispatch = (root / "tools/emulator/opengl/host/libs/libOpenglRender/GLDispatch.cpp").read_text()
renderer_gles2_dispatch = (root / "tools/emulator/opengl/host/libs/libOpenglRender/GL2Dispatch.cpp").read_text()
framebuffer_header = (root / "tools/emulator/opengl/host/libs/libOpenglRender/FrameBuffer.h").read_text()
framebuffer_source = (root / "tools/emulator/opengl/host/libs/libOpenglRender/FrameBuffer.cpp").read_text()
colorbuffer_header = (root / "tools/emulator/opengl/host/libs/libOpenglRender/ColorBuffer.h").read_text()
colorbuffer_source = (root / "tools/emulator/opengl/host/libs/libOpenglRender/ColorBuffer.cpp").read_text()
render_api_header = (root / "tools/emulator/opengl/host/include/libOpenglRender/render_api.h").read_text()
render_api_source = (root / "tools/emulator/opengl/host/libs/libOpenglRender/render_api.cpp").read_text()
gles1_encoder = (root / "tools/emulator/opengl/system/GLESv1_enc/GLEncoder.cpp").read_text()
gles1_header = (root / "tools/emulator/opengl/system/GLESv1_enc/GLEncoder.h").read_text()
gles2_encoder = (root / "tools/emulator/opengl/system/GLESv2_enc/GL2Encoder.cpp").read_text()
gles2_header = (root / "tools/emulator/opengl/system/GLESv2_enc/GL2Encoder.h").read_text()

checks = {
    "emulator renderer test intent is restricted to debuggable builds": (
        "FLAG_DEBUGGABLE" in main_activity
        and "io.github.aaron_gh.guestdroid.action.GOLDFISH_SMOKE" in main_activity
    ),
    "emulator test exercises host attach and renderer shutdown": (
        "RESULT=" in main_activity and "PASS_ATTACH" in main_activity
        and "STOP=PASS" in emulator_smoke
        and "GuestView ANativeWindow attached" in emulator_smoke
        and "Renderer shutdown completed" in emulator_smoke
    ),
    "foreground-service compatibility smoke test is debug-only and does not start a guest": (
        "FLAG_DEBUGGABLE" in main_activity
        and "GuestService.ACTION_COMPATIBILITY_SMOKE" in main_activity
        and "ACTION_COMPATIBILITY_SMOKE.equals(action)" in guest_service
        and "startForeground(1, notification(), foregroundServiceType())" in guest_service
        and "FGS_COMPATIBILITY_START=PASS" in guest_service
        and "stopSelf(startId)" in guest_service
    ),
    "emulator smoke script verifies foreground-service start and stop": (
        "FOREGROUND_SERVICE_SMOKE" in emulator_smoke
        and "FGS_COMPATIBILITY_START=PASS" in emulator_smoke
        and "FGS_COMPATIBILITY_STOP=PASS" in emulator_smoke
        and "EXPECTED_EMULATOR_API" in emulator_smoke
    ),
    "host and guest Android compatibility is documented separately": (
        "Host Android" in compatibility_doc and "Guest Android" in compatibility_doc
        and "Minimum host API: **31 (Android 12)**" in compatibility_doc
        and "API 24: eligible guest image install and restore" in compatibility_doc
        and "API 25: eligible guest image install and incomplete-package rollback" in compatibility_doc
    ),
    "planned host emulator matrix covers the minimum and modern Android releases": all(
        f"| {api} |" in compatibility_doc for api in (31, 34, 36, 37)
    ),
    "Goldfish guest library injection is documented as Android 7-only": (
        "64-bit Android 7.0 (API 24) and Android 7.1 (API 25)" in compatibility_doc
    ),
    "CI runs the ARM64 package on an API 35 x86_64 host-GPU emulator": (
        "reactivecircus/android-emulator-runner@v2.38.0" in emulator_workflow
        and "api-level: 35" in emulator_workflow
        and "arch: x86_64" in emulator_workflow
        and "-gpu host" in emulator_workflow
    ),
    "minimum API 31 emulator verifies the real foreground service without booting a guest": (
        "api-level: 31" in emulator_workflow
        and "EXPECTED_EMULATOR_API: '31'" in emulator_workflow
        and "tests/run-android-host-compat-smoke.sh" in emulator_workflow
        and "ACTION_COMPATIBILITY_SMOKE" in android_host_compat_smoke
        and "FGS_COMPATIBILITY_START=PASS" in android_host_compat_smoke
        and "FGS_COMPATIBILITY_STOP=PASS" in android_host_compat_smoke
        and "am force-stop" in android_host_compat_smoke
        and "gd-run.sh" not in android_host_compat_smoke
    ),
    "emulator tests continue independently after either emulator smoke failure": (
        "always() && steps.verify-apk.outcome == 'success'" in emulator_workflow
        and emulator_workflow.count("always() && steps.verify-apk.outcome == 'success'") == 2
    ),
    "software presenter dynamically loads the optional Goldfish renderer": (
        'dlopen("libguestdroid_goldfish_host.so", RTLD_NOW | RTLD_LOCAL)' in gdhost
        and "dlsym(handle, \"guestdroid_goldfish_prepare\")" in gdhost
        and "#include \"../../native/goldfish/android/GoldfishRendererBridge.h\"" not in gdhost
    ),
    "software framebuffer remains active unless Goldfish owns the Surface": (
        "if (goldfish_surface_active) return;" in gdhost
        and "ANativeWindow_lock(window" in gdhost
    ),
    "surface replacement detaches and reattaches Goldfish": (
        "Java_io_github_aaron_1gh_guestdroid_Native_setSurface" in gdhost
        and "goldfish_detach_locked();" in gdhost
        and "attach_goldfish_surface_locked();" in gdhost
    ),
    "rotation and logical crop are routed through the native renderer": (
        "goldfish_rotation_locked(goldfish_rotation)" in gdhost
        and "goldfish_crop_locked(crop_x, crop_y, crop_w, crop_h)" in gdhost
    ),
    "Java exposes the guarded Goldfish renderer lifecycle": (
        "static native boolean configureGoldfishRenderer(boolean enabled, int framebufferWidth, int framebufferHeight)" in native_java
    ),
    "experimental Goldfish preference defaults off": (
        'getBoolean(KEY_ENABLED, false)' in goldfish_settings
    ),
    "changing renderer preference clears stale session status": ".remove(KEY_STATUS)" in goldfish_settings,
    "Goldfish option has a labelled accessible control and live status": (
        "setContentDescription(getString(R.string.display_goldfish_toggle_accessibility))" in display_settings
        and "setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE)" in display_settings
    ),
    "guest service preflights host before selecting Goldfish guest mode": (
        "Native.configureGoldfishRenderer(true, panelWidth, panelHeight)" in guest_service
        and 'prep.environment().put("GD_GOLDFISH", "1")' in guest_service
        and 'new File(root, ".gd/goldfish-active").isFile()' in guest_service
    ),
    "guest service stops renderer on guest exit": (
        guest_service.count("Native.configureGoldfishRenderer(false, 0, 0)") >= 3
    ),
    "rootfs keeps software default and gates Goldfish to Android 7": (
        'REQUESTED=${3:-0}' in goldfish_rootfs_helper
        and '[ "$API" -eq 24 ] || [ "$API" -eq 25 ]' in goldfish_rootfs_helper
        and 'qemu.gles=$GOLD_FISH' in prepare_rootfs
        and "libc++_shared.so" in goldfish_rootfs_helper
        and 'restore_originals' in goldfish_rootfs_helper
    ),
    "APK packages optional host and guest renderer libraries without hard linking": (
        "libguestdroid_goldfish_host.so" in apk_build
        and "libc++_shared.so" in apk_build
        and "-lguestdroid_goldfish_host" not in apk_build
    ),
    "both guest codecs and Android host renderer package the C++ runtime": (
        'cp "$runtime" "$guest_lib/libc++_shared.so"' in guest_codec_build
        and 'cp "$runtime" "$output/libc++_shared.so"' in host_renderer_build
    ),
    "Goldfish bridge owns an independent native-window reference": (
        "ANativeWindow_acquire(window)" in goldfish_bridge
        and "ANativeWindow_release(g_window)" in goldfish_bridge
    ),
    "emugen uses the declared POSIX getopt interface": "#include <getopt.h>" in emugen_main,
    "guest connection avoids Android-only gettid diagnostics": "gettid()" not in host_connection,
    "host renderer uses Android ANativeWindow platform types": "#if defined(__ANDROID__)" in platform_types and "ANativeWindow* FBNativeWindowType" in platform_types,
    "host renderer loads Android public EGL and GLES drivers": '"libEGL.so"' in renderer_egl_dispatch and '"libGLESv1_CM.so"' in renderer_gles1_dispatch and '"libGLESv2.so"' in renderer_gles2_dispatch,
    "host renderer exposes source-pixel crop API": "setOpenGLDisplayCrop(int x, int y, int width, int height)" in render_api_header and "fb->setDisplayCrop(x, y, width, height)" in render_api_source,
    "renderer rejects hosts without a GLES 2 context": "if (!fb->m_caps.hasGL2)" in framebuffer_source and "GLES 2 host context is unavailable" in framebuffer_source,
    "framebuffer startup logs EGL, context, extension and config failures": all(marker in framebuffer_source for marker in (
        "Goldfish framebuffer init: eglGetDisplay returned EGL_NO_DISPLAY",
        "Goldfish framebuffer init: eglInitialize failed",
        "Goldfish framebuffer init: no compatible EGLConfig",
        "Goldfish framebuffer init: GLES 1 context creation failed",
        "Goldfish framebuffer init: main pbuffer surface creation failed",
        "Goldfish framebuffer init: required EGL/GLES image extensions missing",
        "Goldfish framebuffer init: FBConfig::initConfigList failed",
    )),
    "framebuffer rejects an empty EGL configuration list": "|| n <= 0" in framebuffer_source,
    "framebuffer crop defaults to the complete guest panel": "m_cropW(p_width)" in framebuffer_source and "m_cropH(p_height)" in framebuffer_source,
    "framebuffer presents the selected crop": "post(m_cropX, m_cropY, m_cropW, m_cropH)" in framebuffer_source,
    "color buffer preserves AOSP orientation using cropped texture coordinates": "u0, vTop" in colorbuffer_source and "u1, vBottom" in colorbuffer_source,
    "color buffer clamps crop dimensions to texture bounds": "m_width) - x" in colorbuffer_source and "m_height) - y" in colorbuffer_source,
    "host renderer thread state uses C++ TLS": "static thread_local RenderThreadInfo" in renderer_thread_info and "cutils/threads.h" not in renderer_thread_info,
    "host POSIX thread helper preserves pointer-width exit status": "intptr_t ret = reinterpret_cast<intptr_t>(retval);" in os_thread_unix and "reinterpret_cast<void *>(static_cast<intptr_t>(self->Main()))" in os_thread_unix and "self->m_exitStatus = static_cast<int>(reinterpret_cast<intptr_t>(ret));" in os_thread_unix and "*exitStatus = static_cast<int>(ret);" in os_thread_unix,
    "renderer shutdown connection uses loopback": 'stream->connect("127.0.0.1", s_renderPort)' in renderer_api and 'stream->connect("localhost", s_renderPort)' not in renderer_api,
    "renderer start failures release framebuffer": "FrameBuffer::finalize();" in renderer_api and "if (!s_renderThread->start())" in renderer_api,
    "renderer startup identifies listener and thread failures in Android logcat": (
        'LOGE("Goldfish startup stage: RenderServer::create failed' in renderer_api
        and 'LOGE("Goldfish startup stage: RenderServer thread failed' in renderer_api
    ),
    "renderer shutdown closes its dummy client": "delete dummy;" in renderer_api,
    "renderer server frees exit client socket": "m_exiting = true;\n            delete stream;" in renderer_server,
    "renderer owns and closes listening socket": "~RenderServer();" in renderer_server_header and "delete m_listenSock;" in renderer_server,
    "renderer resource destructors are public to their owners": renderer_server_header.index("public:") < renderer_server_header.index("~RenderServer();") and renderer_thread_header.index("public:") < renderer_thread_header.index("~RenderThread();"),
    "renderer thread owns and closes client stream": "~RenderThread();" in renderer_thread_header and "delete m_stream;" in renderer_thread,
    "GLES 1 encoder checks full-width VBO offsets": "pointerToProtocolOffset" in gles1_encoder and "UINT32_MAX" in gles1_encoder,
    "GLES 1 invalid offsets cancel the draw": "bool sendVertexData(unsigned first, unsigned count);" in gles1_header and gles1_encoder.count("if (!ctx->sendVertexData(") == 3,
    "GLES 1 checks its index-buffer offset": "pointerToProtocolOffset(indices, 0, &indexOffset)" in gles1_encoder,
    "GLES 1 encoder no longer truncates VBO or index pointers": "(GLuint)state->data" not in gles1_encoder and "(GLuint) state->data" not in gles1_encoder and "(GLuint)indices" not in gles1_encoder,
    "GLES 2 encoder checks 32-bit VBO and index offsets": "pointerToProtocolOffsetGles2" in gles2_encoder and "UINT32_MAX" in gles2_encoder,
    "GLES 2 invalid offsets cancel the draw": "bool sendVertexAttributes(GLint first, GLsizei count);" in gles2_header and gles2_encoder.count("if (!ctx->sendVertexAttributes(") == 3,
    "GLES 2 encoder no longer truncates VBO or index pointers": "(GLuint) state->data" not in gles2_encoder and "(GLuint)indices" not in gles2_encoder,
    "GLES 2 forwards the index type with its validated offset": "glDrawElementsOffset(ctx, mode, count, type, indexOffset)" in gles2_encoder,
    "GLES 2 shader strings use matching array deletion": "delete[] str;" in gles2_encoder,
    "guest selects TCP transport": "#define USE_QEMU_PIPE 0" in client,
    "guest connects only to IPv4 loopback": client.count('connect("127.0.0.1", STREAM_PORT_NUM)') == 2,
    "guest sends a 32-bit zero clientFlags preamble": "allocBuffer(sizeof(unsigned int))" in client and "*pClientFlags = 0;" in client,
    "guest checks preamble allocation": "if (!pClientFlags)" in client,
    "guest checks preamble write result": "commitBuffer(sizeof(unsigned int)) < 0" in client,
    "host binds listener to loopback explicitly": "listen(port, true)" in server,
    "host reads the same 32-bit preamble": "readFully(&clientFlags, sizeof(unsigned int))" in server,
    "host creates render thread only after the preamble": (
        "readFully(&clientFlags, sizeof(unsigned int))" in server
        and "RenderThread::create(stream)" in server
        and server.index("readFully(&clientFlags, sizeof(unsigned int))") < server.index("RenderThread::create(stream)")
    ),
    "AOSP stream API keeps localhost-only as default": "int listen(unsigned short port, bool localhost_only = true)" in stream_h,
    "stream rejects non-local listener binds": "if (!localhost_only) return int(ERR_INVALID_SOCKET);" in stream_cpp,
    "stream listener binds to loopback address": "htonl(INADDR_LOOPBACK)" in stream_cpp and "::bind(m_sock" in stream_cpp,
    "stream client rejects non-loopback addresses": "loopback.s_addr != htonl(INADDR_LOOPBACK)" in stream_cpp,
    "stream uses public POSIX sockets rather than private libcutils": "#include <cutils/sockets.h>" not in stream_cpp and "#include <sys/socket.h>" in stream_cpp and "::socket(AF_INET" in stream_cpp,
    "guest thread state uses NDK thread_local storage": "static thread_local EGLThreadInfo info;" in thread_cpp and "bionic_tls.h" not in thread_h,
    "shared GL metadata no longer requires private libutils containers": (
        "std::map<GLuint, BufferData*>" in shared_h
        and "std::mutex" in shared_h
        and "android::" not in shared_cpp
    ),
}

failed = [name for name, ok in checks.items() if not ok]
for name, ok in checks.items():
    print(("PASS" if ok else "FAIL") + ": " + name)
if failed:
    raise SystemExit("Goldfish source-pair verification failed: " + "; ".join(failed))
print("Matched Goldfish source pair verified: AOSP commit 5cba0d859ea71756ff944e21816ecfe7083fb9bb")
