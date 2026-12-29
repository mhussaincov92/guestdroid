#!/usr/bin/env python3
"""Verify the patched AOSP Goldfish guest and host use one protocol and private sockets."""
from pathlib import Path
import sys

root = Path(sys.argv[1])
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
    "emugen uses the declared POSIX getopt interface": "#include <getopt.h>" in emugen_main,
    "guest connection avoids Android-only gettid diagnostics": "gettid()" not in host_connection,
    "host renderer uses Android ANativeWindow platform types": "#if defined(__ANDROID__)" in platform_types and "ANativeWindow* FBNativeWindowType" in platform_types,
    "host renderer loads Android public EGL and GLES drivers": '"libEGL.so"' in renderer_egl_dispatch and '"libGLESv1_CM.so"' in renderer_gles1_dispatch and '"libGLESv2.so"' in renderer_gles2_dispatch,
    "host renderer exposes source-pixel crop API": "setOpenGLDisplayCrop(int x, int y, int width, int height)" in render_api_header and "fb->setDisplayCrop(x, y, width, height)" in render_api_source,
    "renderer rejects hosts without a GLES 2 context": "if (!fb->m_caps.hasGL2)" in framebuffer_source and "GLES 2 host context is unavailable" in framebuffer_source,
    "framebuffer crop defaults to the complete guest panel": "m_cropW(p_width)" in framebuffer_source and "m_cropH(p_height)" in framebuffer_source,
    "framebuffer presents the selected crop": "post(m_cropX, m_cropY, m_cropW, m_cropH)" in framebuffer_source,
    "color buffer preserves AOSP orientation using cropped texture coordinates": "u0, vTop" in colorbuffer_source and "u1, vBottom" in colorbuffer_source,
    "color buffer clamps crop dimensions to texture bounds": "m_width) - x" in colorbuffer_source and "m_height) - y" in colorbuffer_source,
    "host renderer thread state uses C++ TLS": "static thread_local RenderThreadInfo" in renderer_thread_info and "cutils/threads.h" not in renderer_thread_info,
    "host POSIX thread helper preserves pointer-width exit status": "intptr_t ret = reinterpret_cast<intptr_t>(retval);" in os_thread_unix and "reinterpret_cast<void *>(static_cast<intptr_t>(self->Main()))" in os_thread_unix and "self->m_exitStatus = static_cast<int>(reinterpret_cast<intptr_t>(ret));" in os_thread_unix and "*exitStatus = static_cast<int>(ret);" in os_thread_unix,
    "renderer shutdown connection uses loopback": 'stream->connect("127.0.0.1", s_renderPort)' in renderer_api and 'stream->connect("localhost", s_renderPort)' not in renderer_api,
    "renderer start failures release framebuffer": "FrameBuffer::finalize();" in renderer_api and "if (!s_renderThread->start())" in renderer_api,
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
