# GuestDroid GPU acceleration: research and design

## Current implementation

GuestDroid currently has two software-rendering stages:

1. The guest Android graphics stack is deliberately configured for software rendering. `tools/prepare-rootfs.sh` writes `qemu=1 qemu.gles=0` into the guest command line. Its own comment says this selects `libGLES_android` and software UI rendering in ThreadedRenderer.
2. Guest SurfaceFlinger composes its layers into GuestDroid's emulated framebuffer. `native/hwcomposer/hwcomposer.c` and `native/hwcomposer/hwc2.c` post framebuffer-backed output; `native/gdsup/gdsup.c` exposes a two-frame RGBX memfd framebuffer. The host JNI in `app/jni/gdhost.c` maps that memory and copies the front frame into an Android `ANativeWindow`.

This makes the guest portable, but it does not give guest applications the phone's GPU for their OpenGL ES work.

The existing `Renderer.java` is not a host-GPU bridge. It installs Google's SwiftShader and supporting guest gralloc/composer components for selected newer guest API levels. SwiftShader is a CPU software renderer. Android 7 does not use that installation path.

## First performance control: guest display scale

Display Settings now offers 50%, 67%, 83% and 100% framebuffer profiles. The default for a fresh settings store is 67% (Balanced). The scale is applied to the maximum guest panel dimensions passed to gdsup. The host display stretches the resulting image to the phone's full view. Guest density is deliberately unchanged, so text and controls become physically larger and fewer items fit on screen. This is an accessibility-friendly trade-off as well as a performance setting; image edges become softer at lower scales.

This reduces the number of guest pixels processed by software graphics. It is a pragmatic performance/clarity trade-off, not hardware acceleration. It takes effect after restarting the guest.

The settings screen also has a host EGL/GLES probe. It creates a tiny off-screen EGL pbuffer context from the app process and reports `GL_VENDOR`, `GL_RENDERER` and `GL_VERSION`. This establishes whether the app can reach a host graphics driver. It does not connect guest rendering to that driver, and the returned renderer string must be examined on the actual Moto G55 before classifying its GPU path.

## Findings from other projects

### Android Emulator Goldfish / emugl / gfxstream

The Android emulator's established design is API forwarding: guest EGL/GLES libraries marshal graphics calls into a command stream; a host renderer decodes the stream and issues calls through the host EGL/OpenGL implementation. The Android emulator's emugl documentation explicitly separates guest encoders from host decoders and identifies the fast pipe transport between them:

- https://android.googlesource.com/platform/external/qemu/+/refs/heads/aosp-emu-30-release/android/android-emugl/README
- https://android.googlesource.com/device/generic/goldfish-opengl/

For Android 7, the older Goldfish/emugl generation is the nearer starting point than assuming a modern gfxstream build can be dropped in. AOSP's Android 7.0 emulator product explicitly packages `libEGL_emulation`, `libGLESv2_emulation`, `libGLESv2_enc`, `lib_renderControl_enc` and the software `libGLES_android` side by side:
- https://android.googlesource.com/platform/build/+/android-7.0.0_r14/target/product/emulator.mk

The emulator's documented fast-pipe service name `opengles` connects to its OpenGL ES emulation process (the older documentation describes a TCP transport on port 22468):
- https://android.googlesource.com/platform/external/qemu/+/refs/heads/master/docs/ANDROID-QEMU-PIPE.TXT

This means the installed Android 7 image may already contain a guest-side Goldfish encoder. The new **Inspect Installed Guest Graphics** diagnostic reads the selected image's build properties, guest command line, EGL configuration and candidate encoder libraries. It is read-only. We should inspect the actual downloaded image before deciding whether to adapt that existing guest client or build a separate Mesa `virpipe` client.

Modern gfxstream is also a candidate for later guest versions, but carries a substantially larger generated protocol and dependency stack.

**Important GuestDroid gap:** `native/gdsup/gdsup.c` currently creates `/dev/qemu_pipe` as a FIFO, fills it and holds it open. The source comment says this is intentionally done to let idle emulator clients open the device and block without consuming CPU. It does not implement the QEMU pipe device protocol and is not a graphics transport. Merely changing `qemu.gles=0` to `1` would make guest emulator EGL clients expect a service that does not exist.

A viable Goldfish-based route would need:
1. A guest-side EGL/GLES encoder built for the guest ABI and API level, with its gralloc / framebuffer integration understood.
2. A real, framed transport in place of the blocking FIFO. This could be a carefully implemented QEMU pipe-compatible endpoint or a GuestDroid-specific Unix-domain socket transport. It must support multiple contexts, command ordering, resource lifetime, errors and synchronization.
3. An Android-side renderer service/library in the GuestDroid app. It would create host EGL contexts, decode guest commands and issue GLES calls using the host Android driver. It must not attempt to load arbitrary private vendor blobs directly.
4. A framebuffer/resource hand-off to the existing display path, with a safe software fallback when the host renderer cannot initialise.

Goldfish remains worth comparing because Android 7's original emulator-era EGL stack was designed around it. The guest currently has no Goldfish pipe kernel device, however, and GuestDroid's FIFO cannot be used as a drop-in replacement for the required device protocol.

### VirGL and Android-hosted Linux containers

VirGL is proven in Android-hosted Linux environments. Linux-For-Android documents a path in which Mesa's guest `virpipe` serialises GL commands over a virtio-gpu transport to an Android-side `virgl_test_server_android`, which creates a context through Android EGL/GLES:

- https://github.com/pdev-labs/Linux-For-Android/blob/main/docs/ARCHITECTURE.md
- https://github.com/Container-On-Android/virglrenderer

The important detail is that these Android-hosted Linux projects use virglrenderer's **vtest socket transport**: the guest Mesa `virpipe` driver sends its command stream directly over a Unix-domain socket to `virgl_test_server_android`. That path does not need the guest to have a virtio-gpu DRM kernel device. The separate virtio-gpu/DRM integration used by QEMU/AVD is a different transport and would require more kernel-side work.

DroidNative is especially useful evidence for a standalone Android app. Its native build script cross-compiles `virgl_test_server` for Android/Bionic with the NDK, statically links virglrenderer and libepoxy, and packages the executable in the APK's native library directory. Its app starts the server with `--use-egl-surfaceless --use-gles --socket-path ...`; the server uses Android's own EGL/GLES driver. Its documented guest side uses Mesa's `virpipe` driver over that Unix socket.

- https://github.com/DroidNative/DroidNativeApp/blob/main/native-host/build.sh
- https://github.com/DroidNative/DroidNativeApp/blob/main/app/src/main/kotlin/app/droidnative/env/Virgl.kt
- https://github.com/DroidNative/DroidNativeApp/blob/main/docs/architecture.md

This is now the most practical host-service proof of concept for GuestDroid. GuestDroid now builds the Android-side `virgl_test_server` executable and provides an optional foreground service that launches it with `--use-egl-surfaceless --use-gles` on a short app-private Unix socket. The service reports whether the socket is listening and keeps a log for diagnostics.

The remaining hard question is the guest client: can we build a Mesa `virpipe` EGL/GLES implementation for the Android 7 guest's Bionic userspace and integrate it with Android's EGL loader, gralloc and SurfaceFlinger? Linux desktop clients working under PRoot do not prove that Android's own EGL loader can use the same libraries. The new host service is therefore **not yet GPU acceleration**; it is the independently testable host half of the connection.

GuestDroid can expose a short app-private Unix socket through PRoot without a new kernel device, because guest processes share the app UID. The host server can therefore be prototyped independently. The guest renderer must remain software until an Android-native Mesa client can complete a real draw test. A server-only integration would be diagnostic infrastructure, not GPU acceleration.

### The Moto G55 PowerVR driver

Imagination's product information lists the BXM-8-256 family as supporting OpenGL ES and Vulkan at the IP level:
- https://www.imaginationtech.com/product/img-bxm-8-256/

Mesa's current PowerVR driver table identifies BXM-8-256 as Volcanic BVNC 35.3.408.101 but lists its upstream Vulkan and OpenGL ES status as N/A. That means we should not assume the open-source Mesa PVR driver is ready for this specific Moto GPU:
- https://docs.mesa3d.org/drivers/powervr.html

The sensible first attempt is to use the phone's already-installed Android EGL/GLES driver through public Android APIs. The new host probe checks that access without copying vendor libraries or requiring root. Its actual result on the Moto is not yet known.

## Proposed implementation sequence

1. **Completed:** add screen-resolution profiles, preserve density, and add a host EGL/GLES capability probe.
2. **Implemented, pending device validation:** package DroidNative's Android-native VirGL test server and add an optional foreground service on an app-private Unix socket. A listening socket alone does not prove GPU rendering.
3. **Inspect the actual Android 7 image:** use the new read-only guest graphics diagnostic to determine whether Goldfish EGL/GLES encoders are present and what graphics configuration the image selects.
4. **Choose and prove one guest path:** if Goldfish encoders are present, investigate implementing their `opengles` host protocol; otherwise build Mesa's Android/Bionic `virpipe` client and test one GLES clear/draw call through the VirGL socket.
5. **Integrate only after proof:** add command ordering, resource handles, buffers, synchronisation, surface resize, errors and clean shutdown, then evaluate SurfaceFlinger/gralloc/HWC.
6. **Acceptance gates:** retain software rendering as the default fallback; never enable acceleration unless its host context, guest handshake and first-frame tests all pass. Verify TalkBack/SandFly, touch mapping, rotation, lifecycle, restart and thermal/memory impact on real hardware.

## Safety and compatibility rules

- Do not expose host `/dev/dri`, GPU kernel devices or private vendor libraries directly to guest apps.
- Do not change the current software-rendering boot properties until a functioning renderer handshake is demonstrated.
- Treat guest command streams as untrusted input. Validate packet lengths, handles, resource sizes and command opcodes; isolate renderer failures from the Android host app.
- Keep the renderer server on an app-private Unix socket; do not expose it on TCP or forward it outside the app.
- Keep server startup opt-in until the guest-side client is operational; stop it when not needed to avoid unnecessary background CPU and memory use.
- Make the host renderer optional and fail closed to the existing software framebuffer.
- Keep the display-resolution setting available even when the GPU backend is unavailable.
