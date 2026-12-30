#!/usr/bin/env python3
"""Apply Android/GuestDroid compatibility changes to the pinned AOSP Goldfish source."""
from pathlib import Path
import sys


def replace_once(text: str, old: str, new: str, label: str) -> str:
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"{label}: expected exactly one source match, found {count}")
    return text.replace(old, new, 1)


def patch_emugen(path: Path) -> None:
    text = path.read_text(encoding="utf-8")
    text = replace_once(text, "#include <stdlib.h>\n",
                        "#include <stdlib.h>\n#include <getopt.h>\n",
                        "declare the POSIX getopt interface")
    path.write_text(text, encoding="utf-8")


def patch_client(path: Path) -> None:
    text = path.read_text(encoding="utf-8")
    text = replace_once(
        text,
        'LOGD("HostConnection::get() New Host Connection established %p, tid %d\\n", con, gettid());',
        'LOGD("HostConnection::get() New Host Connection established %p\\n", con);',
        "remove Android-only gettid from diagnostic logging",
    )
    text = replace_once(
        text,
        'DBG("HostConnection::glEncoder new encoder %p, tid %d", m_glEnc, gettid());',
        'DBG("HostConnection::glEncoder new encoder %p", m_glEnc);',
        "remove Android-only gettid from GLES 1 diagnostic logging",
    )
    text = replace_once(
        text,
        'DBG("HostConnection::gl2Encoder new encoder %p, tid %d", m_gl2Enc, gettid());',
        'DBG("HostConnection::gl2Encoder new encoder %p", m_gl2Enc);',
        "remove Android-only gettid from GLES 2 diagnostic logging",
    )
    text = replace_once(text, "#define  USE_QEMU_PIPE  1", "#define USE_QEMU_PIPE 0",
                        "select the TCP transport")
    # Keep QemuPipeStream.h included: the constant-false legacy branch still needs its type at compile time.\n
    address_count = text.count('stream->connect("10.0.2.2", STREAM_PORT_NUM)')
    if address_count != 2:
        raise SystemExit(f"guest endpoint: expected two AOSP occurrences, found {address_count}")
    text = text.replace('stream->connect("10.0.2.2", STREAM_PORT_NUM)',
                        'stream->connect("127.0.0.1", STREAM_PORT_NUM)')

    lines = text.splitlines()
    allocation_lines = [i for i, line in enumerate(lines)
                        if "allocBuffer(sizeof(unsigned int))" in line]
    if len(allocation_lines) != 1:
        raise SystemExit(f"clientFlags allocation: expected one match, found {len(allocation_lines)}")
    allocation_line = allocation_lines[0]
    pointer_lines = [i for i, line in enumerate(lines[:allocation_line + 1])
                     if "unsigned int *pClientFlags" in line]
    if len(pointer_lines) != 1:
        raise SystemExit("clientFlags pointer declaration was not found exactly once")
    indent = lines[pointer_lines[0]][:len(lines[pointer_lines[0]]) -
                                      len(lines[pointer_lines[0]].lstrip())]
    lines[allocation_line + 1:allocation_line + 1] = [
        indent + "if (!pClientFlags) {",
        indent + "    delete con;",
        indent + "    return NULL;",
        indent + "}",
    ]

    commit_lines = [i for i, line in enumerate(lines)
                    if "con->m_stream->commitBuffer(sizeof(unsigned int))" in line]
    if len(commit_lines) != 1:
        raise SystemExit(f"clientFlags write: expected one commitBuffer call, found {len(commit_lines)}")
    i = commit_lines[0]
    lines[i] = indent + "if (con->m_stream->commitBuffer(sizeof(unsigned int)) < 0) {"
    lines[i + 1:i + 1] = [
        indent + "    delete con;",
        indent + "    return NULL;",
        indent + "}",
    ]
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def patch_server(path: Path) -> None:
    text = path.read_text(encoding="utf-8")
    text = replace_once(text, "m_listenSock->listen(port)",
                        "m_listenSock->listen(port, true)",
                        "force loopback-only server bind")
    path.write_text(text, encoding="utf-8")


def patch_tcp_stream(path: Path) -> None:
    text = path.read_text(encoding="utf-8")
    text = replace_once(text, "#include <cutils/sockets.h>\n", "",
                        "remove private libcutils sockets")
    text = replace_once(text, "#include <netinet/in.h>\n",
                        "#include <arpa/inet.h>\n#include <netinet/in.h>\n#include <sys/socket.h>\n",
                        "use public POSIX IPv4 socket declarations")

    old_listen = """int TcpStream::listen(unsigned short port, bool localhost_only)
{
    if (localhost_only) {
        m_sock = socket_loopback_server(port, SOCK_STREAM);
    } else {
        m_sock = socket_inaddr_any_server(port, SOCK_STREAM);
    }
    if (!valid()) return int(ERR_INVALID_SOCKET);

    return 0;
}"""
    new_listen = """int TcpStream::listen(unsigned short port, bool localhost_only)
{
    // GuestDroid never exposes the renderer to the network. Reject a request to
    // bind all interfaces instead of relying only on the caller's boolean.
    if (!localhost_only) return int(ERR_INVALID_SOCKET);

    m_sock = ::socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (!valid()) return int(ERR_INVALID_SOCKET);

    int reuse = 1;
    ::setsockopt(m_sock, SOL_SOCKET, SO_REUSEADDR, &reuse, sizeof(reuse));
    struct sockaddr_in address = {};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    address.sin_port = htons(port);
    if (::bind(m_sock, (struct sockaddr *)&address, sizeof(address)) < 0
            || ::listen(m_sock, 8) < 0) {
        ::close(m_sock);
        m_sock = -1;
        return int(ERR_INVALID_SOCKET);
    }
    return 0;
}"""
    text = replace_once(text, old_listen, new_listen,
                        "replace private socket listener with loopback-only POSIX listener")

    old_connect = """int TcpStream::connect(const char *hostname, unsigned short port)
{
    m_sock = socket_network_client(hostname, port, SOCK_STREAM);
    if (!valid()) return -1;
    return 0;
}"""
    new_connect = """int TcpStream::connect(const char *hostname, unsigned short port)
{
    // The GuestDroid client must never connect to a remote renderer.
    struct in_addr loopback = {};
    if (!hostname || ::inet_pton(AF_INET, hostname, &loopback) != 1
            || loopback.s_addr != htonl(INADDR_LOOPBACK)) {
        return -1;
    }
    m_sock = ::socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (!valid()) return -1;

    struct sockaddr_in address = {};
    address.sin_family = AF_INET;
    address.sin_addr = loopback;
    address.sin_port = htons(port);
    if (::connect(m_sock, (struct sockaddr *)&address, sizeof(address)) < 0) {
        ::close(m_sock);
        m_sock = -1;
        return -1;
    }
    return 0;
}"""
    text = replace_once(text, old_connect, new_connect,
                        "replace private socket client with loopback-only POSIX client")
    path.write_text(text, encoding="utf-8")


def patch_guest_encoders(gles1: Path, gles2: Path) -> None:
    # GLES 1: offsets are 32-bit fields on the Goldfish wire, even on a 64-bit guest.
    header1_path = gles1.parent / "GLEncoder.h"
    header1 = header1_path.read_text(encoding="utf-8")
    header1 = replace_once(header1, "    void sendVertexData(unsigned first, unsigned count);",
                           "    bool sendVertexData(unsigned first, unsigned count);",
                           "make GLES 1 draw preparation report failure")
    header1_path.write_text(header1, encoding="utf-8")

    one = gles1.read_text(encoding="utf-8")
    one = replace_once(one, "void GLEncoder::sendVertexData(unsigned int first, unsigned int count)",
                       "bool GLEncoder::sendVertexData(unsigned int first, unsigned int count)",
                       "return GLES 1 draw preparation status")
    one = replace_once(one, '#include <assert.h>\n',
                       '#include <assert.h>\n#include <stdint.h>\n',
                       "include pointer-width types in GLES 1 encoder")
    helper1 = """static bool pointerToProtocolOffset(const void *pointer, uintptr_t addend, GLuint *offset)
{
    const uintptr_t base = reinterpret_cast<uintptr_t>(pointer);
    const uintptr_t maxOffset = static_cast<uintptr_t>(UINT32_MAX);
    if (base > maxOffset || addend > maxOffset - base) return false;
    *offset = static_cast<GLuint>(base + addend);
    return true;
}

"""
    one = replace_once(one, "#define DEFINE_AND_VALIDATE_HOST_CONNECTION(ret)",
                       helper1 + "#define DEFINE_AND_VALIDATE_HOST_CONNECTION(ret)",
                       "add checked GLES 1 buffer-offset conversion")
    old_vbo1 = """                this->m_glBindBuffer_enc(this, GL_ARRAY_BUFFER, state->bufferObject);

                switch(i) {"""
    new_vbo1 = """                this->m_glBindBuffer_enc(this, GL_ARRAY_BUFFER, state->bufferObject);
                GLuint vboOffset = 0;
                if (!pointerToProtocolOffset(state->data, static_cast<uintptr_t>(firstIndex), &vboOffset)) {
                    LOGE("GLES 1 buffer offset exceeds the 32-bit Goldfish wire format\\n");
                    this->setError(GL_INVALID_VALUE);
                    return false;
                }

                switch(i) {"""
    one = replace_once(one, old_vbo1, new_vbo1,
                       "validate GLES 1 VBO offset before encoding")
    for expression in [
        "(GLuint)state->data + firstIndex",
        "(GLuint) state->data + firstIndex",
        "(GLuint)state->data+firstIndex",
    ]:
        count = one.count(expression)
        if count == 0:
            raise SystemExit(f"GLES 1 pointer conversion: expected at least one occurrence of {expression}")
        one = one.replace(expression, "vboOffset")
    old_index1 = """            ctx->sendVertexData(0, count);
            ctx->m_glBindBuffer_enc(self, GL_ELEMENT_ARRAY_BUFFER, ctx->m_state->currentIndexVbo());
            ctx->glDrawElementsOffset(ctx, mode, count, type, (GLuint)indices);"""
    new_index1 = """            if (!ctx->sendVertexData(0, count)) return;
            ctx->m_glBindBuffer_enc(self, GL_ELEMENT_ARRAY_BUFFER, ctx->m_state->currentIndexVbo());
            GLuint indexOffset = 0;
            if (!pointerToProtocolOffset(indices, 0, &indexOffset)) {
                LOGE("GLES 1 index buffer offset exceeds the 32-bit Goldfish wire format\\n");
                ctx->setError(GL_INVALID_VALUE);
                return;
            }
            ctx->glDrawElementsOffset(ctx, mode, count, type, indexOffset);"""
    one = replace_once(one, old_index1, new_index1,
                       "validate GLES 1 element-buffer offset before encoding")
    one = replace_once(
        one,
        """    }
}

void GLEncoder::s_glDrawArrays(void *self, GLenum mode, GLint first, GLsizei count)""",
        """    }
    return true;
}

void GLEncoder::s_glDrawArrays(void *self, GLenum mode, GLint first, GLsizei count)""",
        "return successful GLES 1 draw preparation")
    one = replace_once(one, "    ctx->sendVertexData(first, count);",
                       "    if (!ctx->sendVertexData(first, count)) return;",
                       "cancel GLES 1 draw when VBO offset is invalid")
    one = replace_once(one, "            ctx->sendVertexData(minIndex, maxIndex - minIndex + 1);",
                       "            if (!ctx->sendVertexData(minIndex, maxIndex - minIndex + 1)) return;",
                       "cancel GLES 1 adjusted indexed draw when VBO offset is invalid")
    gles1.write_text(one, encoding="utf-8")

    # GLES 2 uses the same 32-bit Goldfish buffer-offset fields.
    header2_path = gles2.parent / "GL2Encoder.h"
    header2 = header2_path.read_text(encoding="utf-8")
    header2 = replace_once(header2, "    void sendVertexAttributes(GLint first, GLsizei count);",
                           "    bool sendVertexAttributes(GLint first, GLsizei count);",
                           "make GLES 2 draw preparation report failure")
    header2_path.write_text(header2, encoding="utf-8")

    two = gles2.read_text(encoding="utf-8")
    two = replace_once(two, "void GL2Encoder::sendVertexAttributes(GLint first, GLsizei count)",
                       "bool GL2Encoder::sendVertexAttributes(GLint first, GLsizei count)",
                       "return GLES 2 draw preparation status")
    two = replace_once(two, '#include <assert.h>\n',
                       '#include <assert.h>\n#include <stdint.h>\n',
                       "include pointer-width types in GLES 2 encoder")
    helper2 = """static bool pointerToProtocolOffsetGles2(const void *pointer, uintptr_t addend, GLuint *offset)
{
    const uintptr_t base = reinterpret_cast<uintptr_t>(pointer);
    const uintptr_t maxOffset = static_cast<uintptr_t>(UINT32_MAX);
    if (base > maxOffset || addend > maxOffset - base) return false;
    *offset = static_cast<GLuint>(base + addend);
    return true;
}

"""
    two = replace_once(two, "GL2Encoder::GL2Encoder(IOStream *stream)",
                       helper2 + "GL2Encoder::GL2Encoder(IOStream *stream)",
                       "add checked GLES 2 buffer-offset conversion")
    old_vbo2 = """                this->m_glBindBuffer_enc(this, GL_ARRAY_BUFFER, state->bufferObject);
                this->glVertexAttribPointerOffset(this, i, state->size, state->type, state->normalized, state->stride,
                                                  (GLuint) state->data + firstIndex);"""
    new_vbo2 = """                this->m_glBindBuffer_enc(this, GL_ARRAY_BUFFER, state->bufferObject);
                GLuint vboOffset = 0;
                if (!pointerToProtocolOffsetGles2(state->data, static_cast<uintptr_t>(firstIndex), &vboOffset)) {
                    LOGE("GLES 2 vertex buffer offset exceeds the 32-bit Goldfish wire format\\n");
                    this->setError(GL_INVALID_VALUE);
                    return false;
                }
                this->glVertexAttribPointerOffset(this, i, state->size, state->type, state->normalized, state->stride,
                                                  vboOffset);"""
    two = replace_once(two, old_vbo2, new_vbo2,
                       "validate GLES 2 vertex-buffer offset before encoding")
    old_index2 = """            ctx->sendVertexAttributes(0, count);
            ctx->m_glBindBuffer_enc(self, GL_ELEMENT_ARRAY_BUFFER, ctx->m_state->currentIndexVbo());
            ctx->glDrawElementsOffset(ctx, mode, count, type, (GLuint)indices);"""
    new_index2 = """            if (!ctx->sendVertexAttributes(0, count)) return;
            ctx->m_glBindBuffer_enc(self, GL_ELEMENT_ARRAY_BUFFER, ctx->m_state->currentIndexVbo());
            GLuint indexOffset = 0;
            if (!pointerToProtocolOffsetGles2(indices, 0, &indexOffset)) {
                LOGE("GLES 2 index buffer offset exceeds the 32-bit Goldfish wire format\\n");
                ctx->setError(GL_INVALID_VALUE);
                return;
            }
            ctx->glDrawElementsOffset(ctx, mode, count, type, indexOffset);"""
    two = replace_once(two, old_index2, new_index2,
                       "validate GLES 2 element-buffer offset before encoding")
    two = replace_once(
        two,
        """    }
}

void GL2Encoder::s_glDrawArrays(void *self, GLenum mode, GLint first, GLsizei count)""",
        """    }
    return true;
}

void GL2Encoder::s_glDrawArrays(void *self, GLenum mode, GLint first, GLsizei count)""",
        "return successful GLES 2 draw preparation")
    two = replace_once(two, "    ctx->sendVertexAttributes(first, count);",
                       "    if (!ctx->sendVertexAttributes(first, count)) return;",
                       "cancel GLES 2 draw when VBO offset is invalid")
    two = replace_once(two, "            ctx->sendVertexAttributes(minIndex, maxIndex - minIndex + 1);",
                       "            if (!ctx->sendVertexAttributes(minIndex, maxIndex - minIndex + 1)) return;",
                       "cancel GLES 2 adjusted indexed draw when VBO offset is invalid")
    two = replace_once(two, "    delete str;", "    delete[] str;",
                       "match allocated GLES2 shader source array deletion")
    two = replace_once(two, "            char *brace = strrchr(name,'[');",
                       "            const char *brace = strrchr(name,'[');",
                       "preserve constness of GLES2 uniform name")
    gles2.write_text(two, encoding="utf-8")

def patch_thread_info(header: Path, source: Path) -> None:
    h = header.read_text(encoding="utf-8")
    h = replace_once(h, "#include <pthread.h>\n#ifdef HAVE_ANDROID_OS\n#include <bionic_tls.h>\n#endif",
                     "#include <pthread.h>",
                     "remove private Bionic TLS headers")
    h = replace_once(h, "    int           eglError;\n};",
                     "    int           eglError;\n    ~EGLThreadInfo() { delete hostConn; }\n};",
                     "release the per-thread host connection")
    start = h.index("#ifdef HAVE_ANDROID_OS\n    // We have a dedicated TLS slot in bionic")
    end_marker = "#endif // of _THREAD_INFO_H"
    end = h.index(end_marker, start)
    h = h[:start] + """inline EGLThreadInfo* getEGLThreadInfo() {
    return slow_getEGLThreadInfo();
}

\n""" + h[end:]
    header.write_text(h, encoding="utf-8")

    s = source.read_text(encoding="utf-8")
    include = '#include "ThreadInfo.h"\n#include "cutils/threads.h"'
    s = replace_once(s, include,
                     '#include "ThreadInfo.h"',
                     "remove private cutils TLS storage")
    obsolete_destructor = """static void tlsDestruct(void *ptr)
{
    if (ptr) {
        EGLThreadInfo *ti = (EGLThreadInfo *)ptr;
        delete ti->hostConn;
        delete ti;
    }
}

"""
    s = replace_once(s, obsolete_destructor, "", "remove obsolete cutils TLS destructor")
    function_start = s.index("thread_store_t s_tls = THREAD_STORE_INITIALIZER;")
    function_end = s.index("\n}", s.index("EGLThreadInfo *slow_getEGLThreadInfo()", function_start)) + 2
    s = s[:function_start] + """EGLThreadInfo *slow_getEGLThreadInfo()
{
    // NDK-safe thread-local storage. EGLThreadInfo releases its HostConnection
    // when the owning thread exits.
    static thread_local EGLThreadInfo info;
    return &info;
}""" + s[function_end:]
    source.write_text(s, encoding="utf-8")


def patch_renderer_platform_types(path: Path) -> None:
    text = path.read_text(encoding="utf-8")
    old = """#if defined(_WIN32) || defined(__VC32__) && !defined(__CYGWIN__) && !defined(__SCITECH_SNAP__) /* Win32 and WinCE */"""
    new = """#if defined(__ANDROID__)
#include <android/native_window.h>
typedef ANativeWindow* FBNativeWindowType;

#elif defined(_WIN32) || defined(__VC32__) && !defined(__CYGWIN__) && !defined(__SCITECH_SNAP__) /* Win32 and WinCE */"""
    text = replace_once(text, old, new, "add Android native-window platform types")
    path.write_text(text, encoding="utf-8")


def patch_renderer_lifetime(server_cpp: Path, server_h: Path,
                            thread_cpp: Path, thread_h: Path) -> None:
    header = server_h.read_text(encoding="utf-8")
    header = replace_once(header, "public:\n    static RenderServer *create",
                          "public:\n    ~RenderServer();\n    static RenderServer *create",
                          "declare public renderer server resource destructor")
    server_h.write_text(header, encoding="utf-8")

    source = server_cpp.read_text(encoding="utf-8")
    source = replace_once(
        source,
        """RenderServer::RenderServer() :
    m_listenSock(NULL),
    m_exiting(false)
{
}
""",
        """RenderServer::RenderServer() :
    m_listenSock(NULL),
    m_exiting(false)
{
}

RenderServer::~RenderServer()
{
    delete m_listenSock;
    m_listenSock = NULL;
}
""",
        "release listening socket with renderer server",
    )
    source = replace_once(
        source,
        """        if ((clientFlags & IOSTREAM_CLIENT_EXIT_SERVER) != 0) {
            m_exiting = true;
            break;
        }""",
        """        if ((clientFlags & IOSTREAM_CLIENT_EXIT_SERVER) != 0) {
            m_exiting = true;
            delete stream;
            break;
        }""",
        "release accepted socket for renderer shutdown request",
    )
    source = replace_once(
        source,
        """        if (!rt) {
            fprintf(stderr,\"Failed to create RenderThread\\n\");
            delete stream;
        }

        if (!rt->start()) {
            fprintf(stderr,\"Failed to start RenderThread\\n\");
            delete stream;
            delete rt;
        }""",
        """        if (!rt) {
            fprintf(stderr,\"Failed to create RenderThread\\n\");
            delete stream;
            continue;
        }

        if (!rt->start()) {
            fprintf(stderr,\"Failed to start RenderThread\\n\");
            delete rt;
            continue;
        }""",
        "handle renderer-thread allocation and startup failures safely",
    )
    server_cpp.write_text(source, encoding="utf-8")

    header = thread_h.read_text(encoding="utf-8")
    header = replace_once(header, "public:\n    static RenderThread *create",
                          "public:\n    ~RenderThread();\n    static RenderThread *create",
                          "declare public render-thread stream destructor")
    thread_h.write_text(header, encoding="utf-8")

    source = thread_cpp.read_text(encoding="utf-8")
    source = replace_once(
        source,
        """RenderThread::RenderThread() :
    osUtils::Thread(),
    m_stream(NULL),
    m_finished(false)
{
}
""",
        """RenderThread::RenderThread() :
    osUtils::Thread(),
    m_stream(NULL),
    m_finished(false)
{
}

RenderThread::~RenderThread()
{
    delete m_stream;
    m_stream = NULL;
}
""",
        "release client stream when render thread is destroyed",
    )
    thread_cpp.write_text(source, encoding="utf-8")


def patch_os_thread(path: Path) -> None:
    text = path.read_text(encoding="utf-8")
    text = replace_once(text, '#include "osThread.h"\n',
                        '#include "osThread.h"\n#include <stdint.h>\n',
                        "include pointer-width thread result type")
    text = replace_once(text, "    long long int ret=(long long int)retval;",
                        "    intptr_t ret = reinterpret_cast<intptr_t>(retval);",
                        "read POSIX thread result without pointer truncation")
    text = replace_once(text, "    void *ret = (void *)self->Main();",
                        "    void *ret = reinterpret_cast<void *>(static_cast<intptr_t>(self->Main()));",
                        "store POSIX thread result at pointer width")
    text = replace_once(text, "    self->m_exitStatus = (int)ret;",
                        "    self->m_exitStatus = static_cast<int>(reinterpret_cast<intptr_t>(ret));",
                        "recover POSIX thread result at pointer width")
    text = replace_once(text, "        *exitStatus = (int)ret;",
                        "        *exitStatus = static_cast<int>(ret);",
                        "cast the original int thread result explicitly")
    path.write_text(text, encoding="utf-8")


def patch_renderer_require_gles2(path: Path) -> None:
    text = path.read_text(encoding="utf-8")
    marker = """    if (!fb->m_caps.has_eglimage_texture_2d) {
        ERR("Failed: Missing egl_image related extension(s)\\n");"""
    replacement = """    if (!fb->m_caps.hasGL2) {
        ERR("Failed: GLES 2 host context is unavailable\\n");
        delete fb;
        return false;
    }

    if (!fb->m_caps.has_eglimage_texture_2d) {
        ERR("Failed: Missing egl_image related extension(s)\\n");"""
    text = replace_once(text, marker, replacement,
                        "require a host GLES 2 context for Android 7 rendering")
    path.write_text(text, encoding="utf-8")



def patch_renderer_framebuffer_diagnostics(path: Path) -> None:
    """Make every early EGL/framebuffer failure visible in Android logcat."""
    text = path.read_text(encoding="utf-8")
    replacements = [
        (
            """    surface = s_egl.eglCreatePbufferSurface(p_dpy, config, pbufAttribs);
    if (surface == EGL_NO_SURFACE) {""",
            """    surface = s_egl.eglCreatePbufferSurface(p_dpy, config, pbufAttribs);
    if (surface == EGL_NO_SURFACE) {
        LOGE("Goldfish GLES2 probe: eglCreatePbufferSurface failed (EGL error 0x%x)", s_egl.eglGetError());""",
            "log GLES 2 probe pbuffer failures",
        ),
        (
            """    EGLContext ctx = s_egl.eglCreateContext(p_dpy, config,
            EGL_NO_CONTEXT,
            gl2ContextAttribs);
    if (ctx == EGL_NO_CONTEXT) {""",
            """    EGLContext ctx = s_egl.eglCreateContext(p_dpy, config,
            EGL_NO_CONTEXT,
            gl2ContextAttribs);
    if (ctx == EGL_NO_CONTEXT) {
        LOGE("Goldfish GLES2 probe: eglCreateContext failed (EGL error 0x%x)", s_egl.eglGetError());""",
            "log GLES 2 probe context failures",
        ),
        (
            """    if (!s_egl.eglMakeCurrent(p_dpy, surface, surface, ctx)) {""",
            """    if (!s_egl.eglMakeCurrent(p_dpy, surface, surface, ctx)) {
        LOGE("Goldfish GLES2 probe: eglMakeCurrent failed (EGL error 0x%x)", s_egl.eglGetError());""",
            "log GLES 2 probe current-context failures",
        ),
        (
            """        if (!gl2Extensions) {
            // Could not create GLES2 context - drop GL2 capability""",
            """        if (!gl2Extensions) {
            LOGE("Goldfish framebuffer init: GLES 2 probe returned no extension string");
            // Could not create GLES2 context - drop GL2 capability""",
            "log missing GLES 2 probe results",
        ),
        (
            """    if (fb->m_eglDisplay == EGL_NO_DISPLAY) {
        ERR("Failed to Initialize backend EGL display\\n");""",
            """    if (fb->m_eglDisplay == EGL_NO_DISPLAY) {
        LOGE("Goldfish framebuffer init: eglGetDisplay returned EGL_NO_DISPLAY (EGL error 0x%x)", s_egl.eglGetError());
        ERR("Failed to Initialize backend EGL display\\n");""",
            "log EGL display acquisition failures",
        ),
        (
            """    if (!s_egl.eglInitialize(fb->m_eglDisplay, &fb->m_caps.eglMajor, &fb->m_caps.eglMinor)) {
        ERR("Failed to eglInitialize\\n");""",
            """    if (!s_egl.eglInitialize(fb->m_eglDisplay, &fb->m_caps.eglMajor, &fb->m_caps.eglMinor)) {
        LOGE("Goldfish framebuffer init: eglInitialize failed (EGL error 0x%x)", s_egl.eglGetError());
        ERR("Failed to eglInitialize\\n");""",
            "log EGL initialisation failures",
        ),
        (
            """    if (!s_egl.eglChooseConfig(fb->m_eglDisplay, configAttribs,
            &fb->m_eglConfig, 1, &n)) {
        ERR("Failed on eglChooseConfig\\n");""",
            """    if (!s_egl.eglChooseConfig(fb->m_eglDisplay, configAttribs,
            &fb->m_eglConfig, 1, &n) || n <= 0) {
        LOGE("Goldfish framebuffer init: no compatible EGLConfig (count=%d, EGL error 0x%x)", n, s_egl.eglGetError());
        ERR("Failed on eglChooseConfig\\n");""",
            "reject and log empty EGL config results",
        ),
        (
            """    if (fb->m_eglContext == EGL_NO_CONTEXT) {
        printf("Failed to create Context 0x%x\\n", s_egl.eglGetError());""",
            """    if (fb->m_eglContext == EGL_NO_CONTEXT) {
        LOGE("Goldfish framebuffer init: GLES 1 eglCreateContext failed (EGL error 0x%x)", s_egl.eglGetError());
        printf("Failed to create Context 0x%x\\n", s_egl.eglGetError());""",
            "log GLES 1 context failures",
        ),
        (
            """    if (fb->m_pbufContext == EGL_NO_CONTEXT) {
        printf("Failed to create Pbuffer Context 0x%x\\n", s_egl.eglGetError());""",
            """    if (fb->m_pbufContext == EGL_NO_CONTEXT) {
        LOGE("Goldfish framebuffer init: shared pbuffer context creation failed (EGL error 0x%x)", s_egl.eglGetError());
        printf("Failed to create Pbuffer Context 0x%x\\n", s_egl.eglGetError());""",
            "log shared pbuffer context failures",
        ),
        (
            """    if (fb->m_pbufSurface == EGL_NO_SURFACE) {
        printf("Failed to create pbuf surface for FB 0x%x\\n", s_egl.eglGetError());""",
            """    if (fb->m_pbufSurface == EGL_NO_SURFACE) {
        LOGE("Goldfish framebuffer init: main pbuffer surface creation failed (EGL error 0x%x)", s_egl.eglGetError());
        printf("Failed to create pbuf surface for FB 0x%x\\n", s_egl.eglGetError());""",
            "log main pbuffer surface failures",
        ),
        (
            """    if (!fb->bind_locked()) {
        ERR("Failed to make current\\n");""",
            """    if (!fb->bind_locked()) {
        LOGE("Goldfish framebuffer init: making the GLES 1 pbuffer context current failed (EGL error 0x%x)", s_egl.eglGetError());
        ERR("Failed to make current\\n");""",
            "log pbuffer make-current failures",
        ),
        (
            """    if (!fb->m_caps.has_eglimage_texture_2d) {
        ERR("Failed: Missing egl_image related extension(s)\\n");""",
            """    if (!fb->m_caps.has_eglimage_texture_2d) {
        LOGE("Goldfish framebuffer init: required image extensions missing (GLES1/GLES2 GL_OES_EGL_image=%d, EGL_KHR_gl_texture_2D_image=%d)",
             has_gl_oes_image ? 1 : 0, fb->m_caps.has_eglimage_texture_2d ? 1 : 0);
        ERR("Failed: Missing egl_image related extension(s)\\n");""",
            "log missing EGL image extensions",
        ),
        (
            """    if (configStatus == INIT_CONFIG_FAILED) {
        ERR("Failed: Initialize set of configs\\n");""",
            """    if (configStatus == INIT_CONFIG_FAILED) {
        LOGE("Goldfish framebuffer init: FBConfig::initConfigList failed");
        ERR("Failed: Initialize set of configs\\n");""",
            "log framebuffer config enumeration failures",
        ),
        (
            """    if (nGLConfigs == 0) {
        delete fb;""",
            """    if (nGLConfigs == 0) {
        LOGE("Goldfish framebuffer init: EGL supplied no GLES 1 renderable configs");
        delete fb;""",
            "log missing GLES 1 configs",
        ),
    ]
    for old, new, label in replacements:
        text = replace_once(text, old, new, label)
    path.write_text(text, encoding="utf-8")

def patch_renderer_crop(framebuffer_h: Path, framebuffer_cpp: Path,
                        colorbuffer_h: Path, colorbuffer_cpp: Path,
                        render_api_h: Path, render_api_cpp: Path) -> None:
    h = framebuffer_h.read_text(encoding="utf-8")
    h = replace_once(h, "    bool repost();",
                     "    bool repost();\n    void setDisplayCrop(int x, int y, int width, int height);",
                     "expose framebuffer source crop")
    h = replace_once(h, "    int m_height;\n",
                     "    int m_height;\n    int m_cropX;\n    int m_cropY;\n    int m_cropW;\n    int m_cropH;\n",
                     "store framebuffer crop in source pixels")
    framebuffer_h.write_text(h, encoding="utf-8")

    source = framebuffer_cpp.read_text(encoding="utf-8")
    source = replace_once(
        source,
        """    m_width(p_width),
    m_height(p_height),
    m_eglDisplay(EGL_NO_DISPLAY),""",
        """    m_width(p_width),
    m_height(p_height),
    m_cropX(0),
    m_cropY(0),
    m_cropW(p_width),
    m_cropH(p_height),
    m_eglDisplay(EGL_NO_DISPLAY),""",
        "default framebuffer crop to its complete image",
    )
    source = replace_once(source, "ret = (*c).second->post();",
                          "ret = (*c).second->post(m_cropX, m_cropY, m_cropW, m_cropH);",
                          "render only the logical display crop")
    marker = "bool FrameBuffer::repost()\n"
    crop_method = """void FrameBuffer::setDisplayCrop(int x, int y, int width, int height)
{
    m_lock.lock();
    if (x < 0 || y < 0 || width <= 0 || height <= 0
            || x >= m_width || y >= m_height) {
        m_cropX = 0;
        m_cropY = 0;
        m_cropW = m_width;
        m_cropH = m_height;
    } else {
        if (width > m_width - x) width = m_width - x;
        if (height > m_height - y) height = m_height - y;
        m_cropX = x;
        m_cropY = y;
        m_cropW = width;
        m_cropH = height;
    }
    m_lock.unlock();
    repost();
}

"""
    source = replace_once(source, marker, crop_method + marker,
                          "apply crop and repaint latest guest color buffer")
    framebuffer_cpp.write_text(source, encoding="utf-8")

    h = colorbuffer_h.read_text(encoding="utf-8")
    h = replace_once(h, "    bool post();",
                     "    bool post(int x = 0, int y = 0, int width = 0, int height = 0);",
                     "accept source crop in ColorBuffer post")
    h = replace_once(h, "    void drawTexQuad();",
                     "    void drawTexQuad(int x = 0, int y = 0, int width = 0, int height = 0);",
                     "draw textured quad from cropped source coordinates with full-frame defaults")
    colorbuffer_h.write_text(h, encoding="utf-8")

    source = colorbuffer_cpp.read_text(encoding="utf-8")
    source = replace_once(
        source,
        """bool ColorBuffer::post()
{
    s_gl.glBindTexture(GL_TEXTURE_2D, m_tex);
    s_gl.glEnable(GL_TEXTURE_2D);
    s_gl.glTexEnvi(GL_TEXTURE_ENV, GL_TEXTURE_ENV_MODE, GL_REPLACE);
    drawTexQuad();

    return true;
}""",
        """bool ColorBuffer::post(int x, int y, int width, int height)
{
    if (x < 0 || y < 0 || x >= static_cast<int>(m_width) || y >= static_cast<int>(m_height)) {
        x = 0;
        y = 0;
        width = static_cast<int>(m_width);
        height = static_cast<int>(m_height);
    }
    if (width <= 0 || width > static_cast<int>(m_width) - x) width = static_cast<int>(m_width) - x;
    if (height <= 0 || height > static_cast<int>(m_height) - y) height = static_cast<int>(m_height) - y;
    if (width <= 0 || height <= 0) return false;

    s_gl.glBindTexture(GL_TEXTURE_2D, m_tex);
    s_gl.glEnable(GL_TEXTURE_2D);
    s_gl.glTexEnvi(GL_TEXTURE_ENV, GL_TEXTURE_ENV_MODE, GL_REPLACE);
    drawTexQuad(x, y, width, height);

    return true;
}""",
        "render only requested ColorBuffer source rectangle",
    )
    source = replace_once(
        source,
        """void ColorBuffer::drawTexQuad()
{
    GLfloat verts[] = { -1.0f, -1.0f, 0.0f,
                         -1.0f, +1.0f, 0.0f,
                         +1.0f, -1.0f, 0.0f,
                         +1.0f, +1.0f, 0.0f };

    GLfloat tcoords[] = { 0.0f, 1.0f,
                           0.0f, 0.0f,
                           1.0f, 1.0f,
                           1.0f, 0.0f };""",
        """void ColorBuffer::drawTexQuad(int x, int y, int width, int height)
{
    if (x < 0 || y < 0 || x >= static_cast<int>(m_width)
            || y >= static_cast<int>(m_height)) {
        x = 0;
        y = 0;
        width = static_cast<int>(m_width);
        height = static_cast<int>(m_height);
    }
    if (width <= 0 || width > static_cast<int>(m_width) - x)
        width = static_cast<int>(m_width) - x;
    if (height <= 0 || height > static_cast<int>(m_height) - y)
        height = static_cast<int>(m_height) - y;

    GLfloat verts[] = { -1.0f, -1.0f, 0.0f,
                         -1.0f, +1.0f, 0.0f,
                         +1.0f, -1.0f, 0.0f,
                         +1.0f, +1.0f, 0.0f };

    const GLfloat u0 = static_cast<GLfloat>(x) / static_cast<GLfloat>(m_width);
    const GLfloat u1 = static_cast<GLfloat>(x + width) / static_cast<GLfloat>(m_width);
    const GLfloat vTop = 1.0f - static_cast<GLfloat>(y) / static_cast<GLfloat>(m_height);
    const GLfloat vBottom = 1.0f - static_cast<GLfloat>(y + height) / static_cast<GLfloat>(m_height);
    GLfloat tcoords[] = { u0, vTop,
                           u0, vBottom,
                           u1, vTop,
                           u1, vBottom };""",
        "map cropped source pixels to texture coordinates",
    )
    colorbuffer_cpp.write_text(source, encoding="utf-8")

    api_h = render_api_h.read_text(encoding="utf-8")
    api_h = replace_once(api_h, "void setOpenGLDisplayRotation(float zRot);",
                         "void setOpenGLDisplayRotation(float zRot);\nvoid setOpenGLDisplayCrop(int x, int y, int width, int height);",
                         "expose logical framebuffer crop in renderer API")
    render_api_h.write_text(api_h, encoding="utf-8")

    api = render_api_cpp.read_text(encoding="utf-8")
    api = replace_once(
        api,
        "void repaintOpenGLDisplay()\n{",
        """void setOpenGLDisplayCrop(int x, int y, int width, int height)
{
    if (s_renderThread) {
        FrameBuffer *fb = FrameBuffer::getFB();
        if (fb) fb->setDisplayCrop(x, y, width, height);
    }
}

void repaintOpenGLDisplay()
{""",
        "apply requested logical crop through renderer API",
    )
    render_api_cpp.write_text(api, encoding="utf-8")


def patch_renderer_dispatch(egl: Path, gles1: Path, gles2: Path) -> None:
    e = egl.read_text(encoding="utf-8")
    e = replace_once(e, """#elif defined(__APPLE__)
#define DEFAULT_EGL_LIB "libEGL_translator.dylib"
#else
#define DEFAULT_EGL_LIB "libEGL_translator.so"
#endif""",
        """#elif defined(__APPLE__)
#define DEFAULT_EGL_LIB "libEGL_translator.dylib"
#elif defined(__ANDROID__)
#define DEFAULT_EGL_LIB "libEGL.so"
#else
#define DEFAULT_EGL_LIB "libEGL_translator.so"
#endif""",
        "use Android's public EGL driver")
    egl.write_text(e, encoding="utf-8")

    one = gles1.read_text(encoding="utf-8")
    one = replace_once(one, """#elif defined(__APPLE__)
#define DEFAULT_GLES_CM_LIB "libGLES_CM_translator.dylib"
#else
#define DEFAULT_GLES_CM_LIB "libGLES_CM_translator.so"
#endif""",
        """#elif defined(__APPLE__)
#define DEFAULT_GLES_CM_LIB "libGLES_CM_translator.dylib"
#elif defined(__ANDROID__)
#define DEFAULT_GLES_CM_LIB "libGLESv1_CM.so"
#else
#define DEFAULT_GLES_CM_LIB "libGLES_CM_translator.so"
#endif""",
        "use Android's public GLES 1 driver")
    gles1.write_text(one, encoding="utf-8")

    two = gles2.read_text(encoding="utf-8")
    two = replace_once(two, """#elif defined(__APPLE__)
#define DEFAULT_GLES_V2_LIB "libGLES_V2_translator.dylib"
#else
#define DEFAULT_GLES_V2_LIB "libGLES_V2_translator.so"
#endif""",
        """#elif defined(__APPLE__)
#define DEFAULT_GLES_V2_LIB "libGLES_V2_translator.dylib"
#elif defined(__ANDROID__)
#define DEFAULT_GLES_V2_LIB "libGLESv2.so"
#else
#define DEFAULT_GLES_V2_LIB "libGLES_V2_translator.so"
#endif""",
        "use Android's public GLES 2 driver")
    gles2.write_text(two, encoding="utf-8")


def patch_renderer_api(path: Path) -> None:
    text = path.read_text(encoding="utf-8")
    text = replace_once(text, 'stream->connect("localhost", s_renderPort)',
                        'stream->connect("127.0.0.1", s_renderPort)',
                        "make renderer shutdown connection use numeric loopback")
    old_startup = """    s_renderThread = RenderServer::create(portNum);
    if (!s_renderThread) {
        return false;
    }

    s_renderThread->start();"""
    new_startup = """    s_renderThread = RenderServer::create(portNum);
    if (!s_renderThread) {
        LOGE("Goldfish startup stage: RenderServer::create failed to listen on 127.0.0.1:%d", portNum);
        FrameBuffer::finalize();
        return false;
    }

    if (!s_renderThread->start()) {
        LOGE("Goldfish startup stage: RenderServer thread failed to start");
        delete s_renderThread;
        s_renderThread = NULL;
        FrameBuffer::finalize();
        return false;
    }"""
    text = replace_once(text, old_startup, new_startup,
                        "handle renderer listener and thread startup failures")
    old_stop = """    else if (s_renderThread) {

        // wait for the thread to exit
        int status;
        ret = s_renderThread->wait(&status);

        delete s_renderThread;
        s_renderThread = NULL;
    }

    return ret;"""
    new_stop = """    else if (s_renderThread) {

        // wait for the thread to exit
        int status;
        ret = s_renderThread->wait(&status);

        delete s_renderThread;
        s_renderThread = NULL;
    }

    delete dummy;
    return ret;"""
    text = replace_once(text, old_stop, new_stop,
                        "release renderer shutdown connection")
    old_flags = """    unsigned int *pClientFlags = 
                (unsigned int *)stream->allocBuffer(sizeof(unsigned int));
    *pClientFlags = clientFlags;
    stream->commitBuffer(sizeof(unsigned int));

    return stream;"""
    new_flags = """    unsigned int *pClientFlags =
                (unsigned int *)stream->allocBuffer(sizeof(unsigned int));
    if (!pClientFlags) {
        delete stream;
        return NULL;
    }
    *pClientFlags = clientFlags;
    if (stream->commitBuffer(sizeof(unsigned int)) < 0) {
        delete stream;
        return NULL;
    }

    return stream;"""
    text = replace_once(text, old_flags, new_flags,
                        "check renderer shutdown flags allocation and write")
    path.write_text(text, encoding="utf-8")



def patch_renderer_thread_info(path: Path) -> None:
    text = path.read_text(encoding="utf-8")
    lines = text.splitlines(keepends=True)
    matches = [i for i, line in enumerate(lines)
               if line.strip() == '#include "ThreadInfo.h"']
    if len(matches) != 1:
        raise SystemExit("renderer ThreadInfo.cpp must contain exactly one ThreadInfo.h include")
    content_start = sum(len(line) for line in lines[:matches[0] + 1])
    body = """// C++ thread-local storage keeps renderer state private to each render thread.
static thread_local RenderThreadInfo s_renderThreadInfo;

RenderThreadInfo *getRenderThreadInfo()
{
    return &s_renderThreadInfo;
}
"""
    path.write_text(text[:content_start] + "\n" + body, encoding="utf-8")


def patch_shared_group(header: Path, source: Path) -> None:
    h = header.read_text(encoding="utf-8")
    h = replace_once(h,
                     '#include <utils/KeyedVector.h>\n#include <utils/threads.h>\n#include <utils/List.h>',
                     '#include <map>\n#include <list>\n#include <mutex>',
                     "replace private libutils container and mutex headers")
    h = replace_once(h,
                     """    android::DefaultKeyedVector<GLuint, BufferData*>    m_buffers;
    android::DefaultKeyedVector<GLuint, ProgramData*>    m_programs;
    android::List<GLuint> m_shaders;
    mutable android::Mutex       m_lock;""",
                     """    std::map<GLuint, BufferData*> m_buffers;
    std::map<GLuint, ProgramData*> m_programs;
    std::list<GLuint> m_shaders;
    mutable std::mutex m_lock;""",
                     "use NDK-available STL containers and mutex")
    header.write_text(h, encoding="utf-8")

    s = source.read_text(encoding="utf-8")
    s = replace_once(s, '#include "GLSharedGroup.h"',
                     '#include "GLSharedGroup.h"\n#include <mutex>',
                     "include STL lock support")
    helper = """
template <typename Map, typename Key>
static typename Map::mapped_type valueFor(Map &values, const Key &key)
{
    auto it = values.find(key);
    return it == values.end() ? nullptr : it->second;
}

template <typename Map, typename Key, typename Value>
static void addPointer(Map &values, const Key &key, Value *value)
{
    auto result = values.emplace(key, value);
    if (!result.second) delete value;
}

template <typename Map, typename Key, typename Value>
static void replacePointer(Map &values, const Key &key, Value *value)
{
    auto it = values.find(key);
    if (it == values.end()) values.emplace(key, value);
    else {
        delete it->second;
        it->second = value;
    }
}

template <typename Map, typename Key>
static void removePointer(Map &values, const Key &key)
{
    auto it = values.find(key);
    if (it != values.end()) {
        delete it->second;
        values.erase(it);
    }
}

"""
    s = replace_once(s, '#include <mutex>\n', '#include <mutex>\n' + helper,
                     "add NDK-compatible owned map helpers")

    old_ctor = """GLSharedGroup::GLSharedGroup() :
    m_buffers(android::DefaultKeyedVector<GLuint, BufferData*>(NULL)),
    m_programs(android::DefaultKeyedVector<GLuint, ProgramData*>(NULL)),
    m_shaders(android::List<GLuint>())
{
}"""
    new_ctor = """GLSharedGroup::GLSharedGroup()
{
}"""
    s = replace_once(s, old_ctor, new_ctor, "replace libutils container constructor")
    old_dtor = """GLSharedGroup::~GLSharedGroup()
{
    m_buffers.clear();
    m_programs.clear();
}"""
    new_dtor = """GLSharedGroup::~GLSharedGroup()
{
    for (auto &entry : m_buffers) delete entry.second;
    for (auto &entry : m_programs) delete entry.second;
}"""
    s = replace_once(s, old_dtor, new_dtor, "release shared GL object metadata")

    s = s.replace("android::AutoMutex _lock(m_lock);",
                  "std::lock_guard<std::mutex> _lock(m_lock);")
    s = s.replace("m_buffers.valueFor(bufferId)", "valueFor(m_buffers, bufferId)")
    s = s.replace("m_programs.valueFor(program)", "valueFor(m_programs, program)")
    s = replace_once(s, "m_buffers.add(bufferId, new BufferData(size, data));",
                     "addPointer(m_buffers, bufferId, new BufferData(size, data));",
                     "insert shared buffer metadata")
    s = replace_once(s, "m_buffers.replaceValueFor(bufferId, new BufferData(size, data));",
                     "replacePointer(m_buffers, bufferId, new BufferData(size, data));",
                     "replace shared buffer metadata")
    s = replace_once(s, "m_buffers.removeItem(bufferId);",
                     "removePointer(m_buffers, bufferId);",
                     "remove shared buffer metadata")

    old_program_add = """    ProgramData *pData = valueFor(m_programs, program);
    if (pData) 
    {   
        m_programs.removeItem(program);
        delete pData;
    }

    m_programs.add(program,new ProgramData());"""
    new_program_add = """    removePointer(m_programs, program);
    addPointer(m_programs, program, new ProgramData());"""
    s = replace_once(s, old_program_add, new_program_add,
                     "replace shared program metadata")
    old_program_delete = """    ProgramData *pData = valueFor(m_programs, program);
    if (pData)
        delete pData;
    m_programs.removeItem(program);"""
    s = replace_once(s, old_program_delete, "    removePointer(m_programs, program);",
                     "remove shared program metadata")
    iterator_declaration = "android::List<GLuint>::iterator iter;"
    iterator_count = s.count(iterator_declaration)
    if iterator_count != 2:
        raise SystemExit(f"use standard shader list iterator: expected two source matches, found {iterator_count}")
    s = s.replace(iterator_declaration, "std::list<GLuint>::iterator iter;")

    if "android::" in s or "m_programs.removeItem" in s or "m_buffers.valueFor" in s:
        raise SystemExit("libutils shared-group symbols remain after the NDK compatibility patch")
    source.write_text(s, encoding="utf-8")


def main() -> None:
    if len(sys.argv) != 2:
        raise SystemExit("usage: patch_source.py <AOSP checkout root>")
    root = Path(sys.argv[1])
    common = root / "tools/emulator/opengl/shared/OpenglCodecCommon"
    system = root / "tools/emulator/opengl/system/OpenglSystemCommon"
    renderer = root / "tools/emulator/opengl/host/libs/libOpenglRender"
    patch_emugen(root / "tools/emulator/opengl/host/tools/emugen/main.cpp")
    patch_guest_encoders(
        root / "tools/emulator/opengl/system/GLESv1_enc/GLEncoder.cpp",
        root / "tools/emulator/opengl/system/GLESv2_enc/GL2Encoder.cpp",
    )
    patch_client(system / "HostConnection.cpp")
    patch_server(renderer / "RenderServer.cpp")
    patch_renderer_platform_types(
        root / "tools/emulator/opengl/host/include/libOpenglRender/render_api_platform_types.h")
    patch_renderer_thread_info(renderer / "ThreadInfo.cpp")
    patch_os_thread(root / "tools/emulator/opengl/shared/OpenglOsUtils/osThreadUnix.cpp")
    patch_renderer_lifetime(
        renderer / "RenderServer.cpp",
        renderer / "RenderServer.h",
        renderer / "RenderThread.cpp",
        renderer / "RenderThread.h",
    )
    patch_renderer_require_gles2(renderer / "FrameBuffer.cpp")
    patch_renderer_framebuffer_diagnostics(renderer / "FrameBuffer.cpp")
    patch_renderer_crop(
        renderer / "FrameBuffer.h",
        renderer / "FrameBuffer.cpp",
        renderer / "ColorBuffer.h",
        renderer / "ColorBuffer.cpp",
        root / "tools/emulator/opengl/host/include/libOpenglRender/render_api.h",
        renderer / "render_api.cpp",
    )
    patch_renderer_dispatch(
        renderer / "EGLDispatch.cpp",
        renderer / "GLDispatch.cpp",
        renderer / "GL2Dispatch.cpp",
    )
    patch_renderer_api(renderer / "render_api.cpp")
    patch_tcp_stream(common / "TcpStream.cpp")
    patch_thread_info(system / "ThreadInfo.h", system / "ThreadInfo.cpp")
    patch_shared_group(common / "GLSharedGroup.h", common / "GLSharedGroup.cpp")
    print("Applied pinned GuestDroid loopback, NDK, renderer lifecycle, crop and 64-bit offset patches.")

if __name__ == "__main__":
    main()
