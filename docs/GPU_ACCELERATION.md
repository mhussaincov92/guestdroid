# GuestDroid GPU acceleration: research and design

## Current implementation

GuestDroid currently has two software-rendering stages:

1. The guest Android graphics stack is deliberately configured for software rendering. `tools/prepare-rootfs.sh` writes `qemu=1 qemu.gles=0` into the guest command line. Its own comment says this selects `libGLES_android` and software UI rendering in ThreadedRenderer.
2. Guest SurfaceFlinger composes its layers into GuestDroid's emulated framebuffer. `native/hwcomposer/hwcomposer.c` and `native/hwcomposer/hwc2.c` post framebuffer-backed output; `native/gdsup/gdsup.c` exposes a two-frame RGBX memfd framebuffer. The host JNI in `app/jni/gdhost.c` maps that memory and copies the front frame into an Android `ANativeWindow`.

This makes the guest portable, but it does not give guest applications the phone's GPU for their OpenGL ES work.

The existing `Renderer.java` is not a host-GPU bridge. It installs Google's SwiftShader and supporting guest gralloc/composer components for selected newer guest API levels. SwiftShader is a CPU software renderer. Android 7 does not use that installation path.

## First performance control: guest display scale

Display Settings now offers 50%, 67%, 83% and 100% framebuffer profiles. The default for a fresh settings store is 67% (Balanced). The scale is applied to the maximum guest panel dimensions passed to gdsup. The host display stretches the resulting image to the phone's full view. Guest density is deliberately unchanged so text and controls do not become physically tiny.

This reduces the number of guest pixels processed by software graphics. It is a pragmatic performance/clarity trade-off, not hardware acceleration. It takes effect after restarting the guest.

The settings screen also has a host EGL/GLES probe. It creates a tiny off-screen EGL pbuffer context from the app process and reports `GL_VENDOR`, `GL_RENDERER` and `GL_VERSION`. This establishes whether the app can reach a host graphics driver. It does not connect guest rendering to that driver, and the returned renderer string must be examined on the actual Moto G55 before classifying its GPU path.

## Findings from other projects

### Android Emulator Goldfish / emugl / gfxstream

The Android emulator's established design is API forwarding: guest EGL/GLES libraries marshal graphics calls into a command stream; a host renderer decodes the stream and issues calls through the host EGL/OpenGL implementation. The Android emulator's emugl documentation explicitly separates guest encoders from host decoders and identifies the fast pipe transport between them:

- https://android.googlesource.com/platform/external/qemu/+/refs/heads/aosp-emu-30-release/android/android-emugl/README
- https://android.googlesource.com/device/generic/goldfish-opengl/

For Android 7, the older Goldfish/emugl generation is the nearer starting point than assuming a modern gfxstream build can be dropped in. Modern gfxstream is also a candidate for later guest versions, but carries a substantially larger generated protocol and dependency stack.

**Important GuestDroid gap:** `native/gdsup/gdsup.c` currently creates `/dev/qemu_pipe` as a FIFO, fills it and holds it open. The source comment says this is intentionally done to let idle emulator clients open the device and block without consuming CPU. It does not implement the QEMU pipe device protocol and is not a graphics transport. Merely changing `qemu.gles=0` to `1` would make guest emulator EGL clients expect a service that does not exist.

A viable Goldfish-based route would need:
1. A guest-side EGL/GLES encoder built for the guest ABI and API level, with its gralloc / framebuffer integration understood.
2. A real, framed transport in place of the blocking FIFO. This could be a carefully implemented QEMU pipe-compatible endpoint or a GuestDroid-specific Unix-domain socket transport. It must support multiple contexts, command ordering, resource lifetime, errors and synchronization.
3. An Android-side renderer service/library in the GuestDroid app. It would create host EGL contexts, decode guest commands and issue GLES calls using the host Android driver. It must not attempt to load arbitrary private vendor blobs directly.
4. A framebuffer/resource hand-off to the existing display path, with a safe software fallback when the host renderer cannot initialise.

### VirGL and Android-hosted Linux containers

VirGL is proven in Android-hosted Linux environments. Linux-For-Android documents a path in which Mesa's guest `virpipe` serialises GL commands over a virtio-gpu transport to an Android-side `virgl_test_server_android`, which creates a context through Android EGL/GLES:

- https://github.com/pdev-labs/Linux-For-Android/blob/main/docs/ARCHITECTURE.md
- https://github.com/Container-On-Android/virglrenderer

This is useful evidence that an Android app can host a renderer using its own EGL access. It is not directly reusable in the current GuestDroid guest. Those Linux approaches depend on a guest-side Mesa virpipe driver and a virtio-gpu/DRM device. GuestDroid runs an Android userspace under PRoot with a user-space supervisor; it does not currently provide a Linux kernel DRM driver or a virtio-gpu device. Adding a virgl server alone would therefore leave the guest with no compatible client/device.

VirGL may become relevant if GuestDroid later adds a real virtual DRM device or runs a Linux guest with the required kernel support. It is not the shortest route for Android 7 today.

### The Moto G55 PowerVR driver

Imagination's product information lists the BXM-8-256 family as supporting OpenGL ES and Vulkan at the IP level:
- https://www.imaginationtech.com/product/img-bxm-8-256/

Mesa's current PowerVR driver table identifies BXM-8-256 as Volcanic BVNC 35.3.408.101 but lists its upstream Vulkan and OpenGL ES status as N/A. That means we should not assume the open-source Mesa PVR driver is ready for this specific Moto GPU:
- https://docs.mesa3d.org/drivers/powervr.html

The sensible first attempt is to use the phone's already-installed Android EGL/GLES driver through public Android APIs. The new host probe checks that access without copying vendor libraries or requiring root. Its actual result on the Moto is not yet known.

## Proposed implementation sequence

1. **Completed in this change:** add screen-resolution profiles, preserve density, and add a host EGL/GLES capability probe.
2. **Next proof of concept:** build a minimal Android-side renderer service/library and a local socket transport test that can create a context, receive a small command packet, draw a test surface and return a result. Keep this independent of the guest boot path.
3. **Guest integration prototype:** build or adapt the Android 7 Goldfish guest EGL/GLES encoder and prove a single GLES clear/draw operation can travel through the transport.
4. **Protocol and resource work:** add context management, buffers, fences/synchronisation, surface resize, error reporting and clean shutdown. Only then consider wiring the path into SurfaceFlinger and the guest gralloc/HWC.
5. **Later guest APIs:** evaluate gfxstream and/or VirGL separately for newer guests; do not assume one backend supports every Android guest version.
6. **Acceptance gates:** retain software rendering as the default fallback; never enable the GPU path unless its host context, guest handshake and first-frame tests all pass. Verify TalkBack/SandFly, touch-coordinate mapping, screen rotation, app lifecycle, guest restart and thermal/memory impact on real hardware.

## Safety and compatibility rules

- Do not expose host `/dev/dri`, GPU kernel devices or private vendor libraries directly to guest apps.
- Do not change the current software-rendering boot properties until a functioning renderer handshake is demonstrated.
- Treat guest command streams as untrusted input. Validate packet lengths, handles, resource sizes and command opcodes; isolate renderer failures from the Android host app.
- Make the host renderer optional and fail closed to the existing software framebuffer.
- Keep the display-resolution setting available even when the GPU backend is unavailable.
