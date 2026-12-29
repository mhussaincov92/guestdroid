# Goldfish GLES transport and codec source pin

GuestDroid's Goldfish bridge is based on one matched AOSP source snapshot for both ends:

- Repository: `https://android.googlesource.com/platform/development`
- Commit: `5cba0d859ea71756ff944e21816ecfe7083fb9bb`
- Guest connection: `tools/emulator/opengl/system/OpenglSystemCommon/HostConnection.cpp`
- Guest GLES 1 encoder: `tools/emulator/opengl/system/GLESv1_enc`
- Guest GLES 2 encoder: `tools/emulator/opengl/system/GLESv2_enc`
- Guest render-control encoder: `tools/emulator/opengl/system/renderControl_enc`
- Host listener: `tools/emulator/opengl/host/libs/libOpenglRender/RenderServer.cpp`
- Host GLES 1 decoder: `tools/emulator/opengl/host/libs/GLESv1_dec`
- Host GLES 2 decoder: `tools/emulator/opengl/host/libs/GLESv2_dec`
- Host render-control decoder: `tools/emulator/opengl/host/libs/renderControl_dec`
- Shared stream: `tools/emulator/opengl/shared/OpenglCodecCommon/TcpStream.cpp` and `TcpStream.h`

The guest writes a zero-valued 32-bit `clientFlags` field immediately after connecting. The host reads that same field before it creates a render thread. All three encoder/decoder families are generated from the same protocol specifications in this pinned source snapshot; do not mix generated sources from different AOSP revisions.

## Transport safety and NDK port

The AOSP client is patched from QEMU-pipe transport to TCP at `127.0.0.1:22468`. The host server explicitly requests localhost-only binding. The shared `TcpStream` implementation is patched to use public POSIX socket APIs instead of Android's private `libcutils` socket helpers. It rejects non-loopback bind requests and non-loopback client destinations, rather than relying on a caller to choose the safe option.

The guest thread state uses C++ `thread_local` instead of private Bionic TLS slots. The shared GL object metadata uses equivalent STL maps, lists and mutexes instead of non-NDK `libutils` containers. These adaptations avoid depending on private platform headers or hidden libraries from an ordinary Android NDK application.

## What the build currently produces

`native/goldfish/build.sh` checks out the exact AOSP commit, applies the compatibility patches, checks the client/server protocol shape, and compiles the real AOSP `TcpStream.cpp` into a loopback handshake test. The test checks the four-byte zero preamble, a response from the listener, and rejection of non-loopback bind/connect requests.

`native/goldfish/build-codecs.sh` then builds the pinned `emugen` generator and creates both sides of all three protocol families from the same source specifications. It cross-compiles these guest libraries for ARM64 Android API 24:

- `libGLESv1_enc.so`
- `libGLESv2_enc.so`
- `lib_renderControl_enc.so`
- `libOpenglSystemCommon.so`

It also compiles the matched ARM64 host decoder archives:

- `libGLESv1_dec.a`
- `libGLESv2_dec.a`
- `lib_renderControl_dec.a`

The products are build outputs under `build/goldfish/guest-libs` and `build/goldfish/host-decoders`. They are not yet installed into a guest root filesystem or bundled as an active renderer in the APK. Keeping them as separate outputs preserves the original guest graphics files and provides a rollback-safe integration point.

## Remaining host-renderer work

The decoder archives are the protocol decoder half, not the complete `libOpenglRender` server. AOSP's old Linux subwindow backend uses X11 and cannot run inside GuestDroid. The remaining work is to build the RenderServer/RenderThread/FrameBuffer core against Android's public EGL/GLES APIs, replace the X11 subwindow with an `ANativeWindow` adapter around GuestDroid's own `SurfaceView` surface, and keep the server bound to loopback.

The Android host EGL probe checks initial framebuffer requirements, but passing that probe is not a real-render test. A real guest GLES context must connect, decode commands, submit a draw and display a frame before the feature can be called accelerated.

Guest boot remains configured for software GLES (`qemu.gles=0`) throughout this development stage. Do not switch it to `qemu.gles=1`, overwrite the installed guest encoder libraries, or advertise hardware acceleration until the Android host server and a real GLES draw test have passed.