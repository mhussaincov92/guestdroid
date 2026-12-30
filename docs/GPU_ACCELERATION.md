# GuestDroid GPU acceleration: research and design

## Android Emulator result (30 December 2026)

The API 35 x86_64 Google APIs emulator booted, installed the ARM64 test APK through its native bridge, and launched GuestDroid. The Goldfish host server then rejected the graphics stack because the EGL/GLES extension set visible to the app did not include GL_OES_EGL_image or EGL_KHR_gl_texture_2D_image. The startup log reported both capability checks as zero.

The SwiftShader run therefore proves app installation and the native-window test path up to EGL capability validation, but it does not prove host-renderer startup. The CI smoke test is being changed to try the emulator's host-GPU backend. The required extension checks remain strict; they must not be disabled just to make an emulator lane pass.


Host-versus-guest Android version limits and the planned emulator test matrix are tracked in [ANDROID_COMPATIBILITY.md](ANDROID_COMPATIBILITY.md).

## Current implementation

GuestDroid currently has two software-rendering stages:

1. The guest Android graphics stack is deliberately configured for software rendering. `tools/prepare-rootfs.sh` writes `qemu=1 qemu.gles=0` into the guest command line. Its own comment says this selects `libGLES_android` and software UI rendering in ThreadedRenderer.
2. Guest SurfaceFlinger composes its layers into GuestDroid's emulated framebuffer. `native/hwcomposer/hwcomposer.c` and `native/hwcomposer/hwc2.c` post framebuffer-backed output; `native/gdsup/gdsup.c` exposes a two-frame RGBX memfd framebuffer. The host JNI in `app/jni/gdhost.c` maps that memory and copies the front frame into an Android `ANativeWindow`.

This makes the guest portable, but it does not give guest applications the phone's GPU for their OpenGL ES work.

The existing `Renderer.java` is not a host-GPU bridge. It installs Google's SwiftShader and supporting guest gralloc/composer components for selected newer guest API levels. SwiftShader is a CPU software renderer. Android 7 does not use that installation path.

## First performance control: guest display scale

Display Settings now offers 50%, 67%, 83% and 100% framebuffer profiles. The default for a fresh settings store is 67% (Balanced). The scale is applied to the maximum guest panel dimensions passed to gdsup. The host display stretches the resulting image to the phone's full view. Guest density is deliberately unchanged, so text and controls become physically larger and fewer items fit on screen. This is an accessibility-friendly trade-off as well as a performance setting; image edges become softer at lower scales.

This reduces the number of guest pixels processed by software graphics. It is a pragmatic performance/clarity trade-off, not hardware acceleration. It takes effect after restarting the guest.

The settings screen also has a read-only host EGL/GLES probe. It creates GLES 2 and GLES 1 contexts using EGL configurations that support both window and pbuffer surfaces, then reports `GL_VENDOR`, `GL_RENDERER` and `GL_VERSION`. It checks the exact initial Goldfish `libOpenglRender` requirements found in AOSP's `FrameBuffer::initialize`: `EGL_KHR_gl_texture_2D_image` and `GL_OES_EGL_image` from both GLES 1 and GLES 2. A passing result means the phone's EGL driver meets those initial prerequisites; it does not prove the complete host renderer can be built, that all later extensions are present, or that guest commands are connected. The live Moto G55 result must be collected from the updated app before choosing the next renderer build.

## CPU, memory and accessibility behaviour

GuestDroid is not a hardware-virtualised Android machine. PRoot presents the guest root filesystem and translates selected system calls, while guest processes execute as ordinary processes under the phone's existing Linux kernel. As a result:

- There is no guest-specific virtual CPU count and GuestDroid does not reserve a fixed set of CPU cores. Guest processes are scheduled by Android/Linux across the CPUs allowed to the GuestDroid app's host process and its task profile. Actual parallel use depends on the workload and the host scheduler.
- There is no preallocated guest RAM pool or GuestDroid-configured guest memory quota. Guest processes allocate memory as they need it; that memory is charged to the host app UID/processes and competes with the rest of Android. The host OS remains responsible for memory pressure and process management.
- The Android 7 image's `dalvik.vm.heapgrowthlimit=48m` and `dalvik.vm.heapsize=256m` are managed-runtime heap settings for guest applications. They are not a 48 MB or 256 MB allocation for the whole guest. Native allocations, graphics buffers, caches and other processes are separate.
- `tools/gd-run.sh` provides guest-compatible stand-ins for cgroup paths through PRoot. Those paths do not create a separate guest CPU or memory controller.

The Android 12-and-later phantom-process handling in `ChildProcessLimit.java` is a child-process-count safeguard. It is not a CPU-core limit or a RAM allocation.

### Moto G55 resource snapshot (29 December 2026)

A host-side `dumpsys meminfo` capture in the user's `big_dump.txt` Library file was taken while GuestDroid and its Android 7 guest were running. It is a point-in-time baseline, not a configured resource limit:

- The phone reported `7,783,636 KB` total RAM (about 7.42 GiB) and memory status `normal`.
- Android reported `4,158,021 KB` Free RAM, including cached process/kernel memory, and `4,320,683 KB` Used RAM. These are Android's accounting categories, not a promise that all free RAM is immediately reclaimable by one app.
- ZRAM showed `353,968 KB` of physical memory backing `1,017,248 KB` of swap data.
- Matching the process list to GuestDroid's app UID/process set gives approximately `818,504 KB` (799 MiB) of summed PSS across 54 processes. This includes the host app and helpers plus the guest's Android system services and apps. It is the useful process-tree baseline; do not sum RSS because shared pages would be counted more than once. It remains a dynamic snapshot and is not a guest RAM reservation.
- Within that total, the dump attributes PSS of about 58.6 MiB to the main GuestDroid app, 13.2 MiB to `libproot.so`, 5.7 MiB to the input helper, 4.7 MiB to the network helper, and 1.9 MiB to `libgdsup.so`. The guest's own `system_server` is about 69.1 MiB PSS, guest SystemUI about 50.8 MiB, guest zygote64 about 19.2 MiB, guest TalkBack about 12.9 MiB, and guest SurfaceFlinger about 12.4 MiB.
- The host-wide memory summary reports about 336 MiB under `GPU` (DMA-BUF plus private GPU memory) and about 156 MiB under `GL mtrack`. These figures cover the whole phone, not GuestDroid alone. They cannot be credited to GuestDroid or added to its process PSS as a per-app GPU figure.

A separate live read of `/proc/9366/status` showed `Cpus_allowed_list: 0-7` for the main GuestDroid process on this eight-core phone. This confirms that the main process is permitted to run on all eight online CPUs; it does not measure actual CPU utilisation, and the memory dump contains no per-core load or CPU-time benchmark. A future performance comparison must capture CPU time and framebuffer timings while a repeatable guest workload is running.

### Guest animation settings

The provisioner sets `window_animation_scale`, `transition_animation_scale` and `animator_duration_scale` to zero after every successful guest boot. This avoids repeatedly animating window opens, transitions and animator effects in the software-rendered guest. It does not disable TalkBack/Backtalk, speech, accessibility focus or touch input. These are guest settings; the host phone's own animations are not changed.

### Host framebuffer timing

The host display path reports a five-second rolling measurement in the Android log under the `GuestDroidHost` tag. It separates time spent waiting for an `ANativeWindow` buffer, copying framebuffer pixels, and posting the buffer, and reports posted frames per second and copied MiB per second. These figures measure the host-side presentation path only; they do not measure how long Android 7's software GLES renderer takes to produce a frame.

## Findings from other projects

### Android Emulator Goldfish / emugl / gfxstream

The Android emulator's established design is API forwarding: guest EGL/GLES libraries marshal graphics calls into a command stream; a host renderer decodes the stream and issues calls through the host EGL/OpenGL implementation. The Android emulator's emugl documentation explicitly separates guest encoders from host decoders and identifies the fast pipe transport between them:

- https://android.googlesource.com/platform/external/qemu/+/refs/heads/aosp-emu-30-release/android/android-emugl/README
- https://android.googlesource.com/device/generic/goldfish-opengl/

For Android 7, the older Goldfish/emugl generation is the nearer starting point than assuming a modern gfxstream build can be dropped in. AOSP's Android 7.0 emulator product explicitly packages `libEGL_emulation`, `libGLESv2_emulation`, `libGLESv2_enc`, `lib_renderControl_enc` and the software `libGLES_android` side by side:
- https://android.googlesource.com/platform/build/+/android-7.0.0_r14/target/product/emulator.mk

GuestDroid now pins one matched AOSP snapshot for both sides of the original Goldfish stream: `platform/development` commit `5cba0d859ea71756ff944e21816ecfe7083fb9bb`. In that exact snapshot, `HostConnection.cpp` and `RenderServer.cpp` agree on the four-byte zero-valued `clientFlags` preamble. The GuestDroid patch switches the guest from the QEMU pipe to TCP and changes the destination to `127.0.0.1:22468`; the host patch explicitly requests `listen(port, true)` for a loopback-only listener. AOSP's matching `TcpStream.h` already defaults that argument to `true`, and GuestDroid makes it explicit at the call site. The source-pair checker verifies both ends and the TCP smoke test checks the four-byte handshake. This is a real transport-stage build, not yet a functioning GLES renderer: the Android host decoder, its Android `ANativeWindow` backend, and the guest-side replacement library still need to be built and tested before enabling guest acceleration.
- https://android.googlesource.com/platform/development/%2B/ad716fc4124ad18ee91e2a334ffc790cc7c02e09/tools/emulator/opengl/system/OpenglSystemCommon/HostConnection.cpp

The TCP path is distinct from the QEMU-pipe `opengles` service-name handshake. GuestDroid deliberately uses a single pinned source revision for both ends so the 32-bit preamble cannot drift. The source listener defaults to loopback-only; the GuestDroid patch also passes `true` explicitly. The first transport build checks out and patches the upstream sources in CI, checks the preamble and listener source, and runs a loopback handshake smoke test. It does not yet claim guest GPU acceleration.
- https://android.googlesource.com/device/generic/goldfish/%2B/fb454b9/opengl/system/OpenglSystemCommon/HostConnection.cpp
- https://android.googlesource.com/platform/development/%2B/5cba0d859ea71756ff944e21816ecfe7083fb9bb/tools/emulator/opengl/host/libs/libOpenglRender/RenderServer.cpp

The matching AOSP host `RenderThread` then feeds the encoded stream to the GLESv1 decoder, GLESv2 decoder and render-control decoder:
- https://android.googlesource.com/platform/development/%2B/ad716fc4124ad18ee91e2a334ffc790cc7c02e09/tools/emulator/opengl/host/libs/libOpenglRender/RenderThread.cpp

For GuestDroid, PRoot does not create a separate network namespace, so guest processes use the Android app's network namespace. A GuestDroid-specific build of the guest transport could therefore target `127.0.0.1:22468` instead of the emulator-only `10.0.2.2` gateway. The matching host listener must bind to loopback only. AOSP revisions differ here too: some `TcpStream::listen(port)` implementations bind to loopback by construction, while another accepts `listen(port, localhost_only)` and binds to all interfaces when the flag is false. GuestDroid must explicitly verify the selected implementation and enforce loopback-only binding instead of assuming the default is private:
- https://android.googlesource.com/platform/development/%2B/f84558cf16844b6c96e0744544ff2094bc4dbf50/tools/emulator/opengl/shared/OpenglCodecCommon/TcpStream.cpp
- https://android.googlesource.com/platform/development/%2B/ad716fc4124ad18ee91e2a334ffc790cc7c02e09/tools/emulator/opengl/shared/OpenglCodecCommon/TcpStream.cpp

This means the installed Android 7 image may already contain a guest-side Goldfish encoder. The new **Inspect Installed Guest Graphics** diagnostic reads the selected image's build properties, guest command line, EGL configuration and candidate encoder libraries. It is read-only. The source TCP branch can preserve the existing GLES encoders, but GuestDroid still needs to rebuild the transport library for the guest ABI/API level and confirm it matches the libraries in the actual image.

Modern gfxstream is also a candidate for later guest versions, but carries a substantially larger generated protocol and dependency stack.

**Important GuestDroid gap:** `native/gdsup/gdsup.c` currently creates `/dev/qemu_pipe` as a FIFO, fills it and holds it open. The source comment says this is intentionally done to let idle emulator clients open the device and block without consuming CPU. It does not implement the QEMU pipe device protocol and is not a graphics transport. Merely changing `qemu.gles=0` to `1` would make guest emulator EGL clients expect a service that does not exist.

**Host renderer porting constraints:** AOSP's older `libOpenglRender` is not a ready-made Android app library. Its Linux renderer starts a separate `emulator_renderer` process, and its Linux subwindow implementation uses X11. `FrameBuffer::initialize` creates an EGL window surface and uses it as the render target. GuestDroid needs an Android in-process renderer path: provide an `ANativeWindow` obtained from the app's own `Surface`, replace the Linux/X11 subwindow implementation, and run the render server on an app-owned thread. The renderer's EGL/GLES dispatch supports selecting libraries through `ANDROID_EGL_LIB`, `ANDROID_GLESv1_LIB` and `ANDROID_GLESv2_LIB`, which can be pointed at Android's public system EGL/GLES libraries after the NDK port is validated:
- https://android.googlesource.com/platform/development/%2B/ad716fc4124ad18ee91e2a334ffc790cc7c02e09/tools/emulator/opengl/host/libs/libOpenglRender/EGLDispatch.cpp
- https://android.googlesource.com/platform/development/%2B/ad716fc4124ad18ee91e2a334ffc790cc7c02e09/tools/emulator/opengl/host/libs/libOpenglRender/GLDispatch.cpp

The old host build also imports decoder and codec utility libraries and uses Android framework utility types. A custom NDK build must resolve those dependencies rather than assuming the desktop `Android.mk` host targets can be linked directly into an APK.

A viable Goldfish-based route therefore needs:
1. Verify the API24-era AOSP source against the installed Android 7 guest libraries.
2. Build a guest `libOpenglSystemCommon` transport variant for the guest ABI. Preserve the GLESv1, GLESv2 and render-control encoders, switch their stream to `127.0.0.1:22468`, and leave the original guest libraries available for rollback.
3. Port the matching host decoders/render server to Android/Bionic. Add an in-process server, use the app's `ANativeWindow` as the EGL window surface, select the public phone EGL/GLES libraries, and bind the TCP listener to `127.0.0.1` only.
4. Add a diagnostic handshake and packet counters first. Validate multiple guest contexts, command ordering, resource lifetime, errors and synchronisation before treating any guest draw as accelerated.
5. Hand the rendered frame to GuestDroid's existing display path, with a safe software fallback when the host renderer cannot initialise.

Goldfish remains the leading first investigation because Android 7's original emulator-era EGL stack was designed around it. The proposed TCP transport is a source-level alternative to the absent QEMU pipe device; the existing FIFO must not be represented as a functioning pipe or reused as a graphics stream.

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

## Matched Goldfish transport build

The first transport stage is now in `native/goldfish/`:

1. Pinned the client and server to the same AOSP `platform/development` commit.
2. Patched the guest client to use TCP loopback port 22468 instead of the absent QEMU pipe and to fail cleanly if writing the four-byte preamble fails.
3. Patched the host listener to request loopback-only binding explicitly.
4. Added a CI source-pair verifier and a native four-byte handshake smoke test.

The matched client codecs, host decoder archives and Android in-process renderer now have separate NDK build stages. The host implementation uses Android's public EGL/GLES libraries and an `ANativeWindow` adapter instead of X11. GuestDroid's JNI presenter has an opt-in bridge to that renderer, while dynamically loading the host library only when the option is selected. The APK build packages the host renderer and its C++ runtime, and the Android 7 guest assets include the matching encoders and runtime.

The latest automatic CI run is still validating the complete package and build chain. No real-device test has been performed. Keep the option off by default and do not claim acceleration until an Android 7 guest connects, issues a GLES draw, and a rendered frame is confirmed on the phone.

## Proposed implementation sequence

1. **Completed:** add screen-resolution profiles, preserve density, and add a host EGL/GLES probe that also checks the initial Goldfish EGL/GLES prerequisites. Device validation of the expanded probe is pending.
2. **Implemented, pending device validation:** package DroidNative's Android-native VirGL test server and add an optional foreground service on an app-private Unix socket. A listening socket alone does not prove GPU rendering.
3. **Inspect the actual Android 7 image:** use the new read-only guest graphics diagnostic to determine whether Goldfish EGL/GLES encoders are present and what graphics configuration the image selects.
4. **Implemented in the feature branch, pending CI and device validation:** build the matching API24-era Goldfish client/server codecs, host renderer and loopback-only TCP bridge; keep the independent VirGL path available for later comparison.
5. **Current integration stage:** connect the renderer to `GuestView` with opt-in selection, Surface lifecycle, crop, rotation and shutdown. Prove a real guest GLES context and first displayed frame before enabling it by default; then evaluate SurfaceFlinger/gralloc/HWC.
6. **Acceptance gates:** retain software rendering as the default fallback; never enable acceleration unless its host context, guest handshake and first-frame tests all pass. Verify TalkBack/SandFly, touch mapping, rotation, lifecycle, restart and thermal/memory impact on real hardware.

## Safety and compatibility rules

- Do not expose host `/dev/dri`, GPU kernel devices or private vendor libraries directly to guest apps.
- Do not change the current software-rendering boot properties until a functioning renderer handshake is demonstrated.
- Treat guest command streams as untrusted input. Validate packet lengths, handles, resource sizes and command opcodes; isolate renderer failures from the Android host app.
- Keep VirGL on its app-private Unix socket. The separate Goldfish protocol listener must bind only to IPv4 loopback `127.0.0.1:22468`; never expose it on device network interfaces or forward it outside the app.
- Keep server startup opt-in until the guest-side client is operational; stop it when not needed to avoid unnecessary background CPU and memory use.
- Make the host renderer optional and fail closed to the existing software framebuffer.
- Keep the display-resolution setting available even when the GPU backend is unavailable.

## Matched Goldfish codec build (29 December 2026)

The first matched-codec build has now been added to the feature branch. It pins both ends to AOSP `platform/development` commit `5cba0d859ea71756ff944e21816ecfe7083fb9bb`. The source pair uses the same zero-valued 32-bit `clientFlags` preamble, then generates the GLES 1, GLES 2 and render-control guest encoders and host decoders from the matching protocol definitions.

The NDK build adapts the old source away from private Android platform interfaces: its TCP stream now uses public POSIX sockets and refuses non-loopback bindings/destinations; guest thread state uses C++ thread-local storage; and the shared GL metadata uses STL containers instead of `libutils` classes. The transport smoke test compiles and runs the actual patched AOSP `TcpStream.cpp`, not a separately reimplemented socket protocol.

Expected build outputs are the four API 24 ARM64 guest libraries under `build/goldfish/guest-libs` and three API 31 ARM64 host decoder archives under `build/goldfish/host-decoders`. These are build products only; they are not installed into the Android 7 guest, not included in the app as a live renderer, and not used to change the current `qemu.gles=0` setting.

**Remaining blocker:** the AOSP host decoder archives are not yet a running renderer. GuestDroid still needs the RenderServer/RenderThread/FrameBuffer core linked with these decoders, a Bionic-safe in-process server lifecycle, and an `ANativeWindow` adapter for the existing `GuestView` Surface. Only after a real Android 7 guest GLES context sends commands and a drawn frame appears on the Moto G55 should the feature be presented as hardware acceleration.

## GuestView renderer wiring (29 December 2026)

The feature branch now contains an experimental end-to-end wiring path:

- An accessible Display Settings checkbox opts into Goldfish rendering; it defaults off.
- Before guest boot, GuestDroid attempts to start the Android EGL/GLES host renderer and attach it to the current `GuestView` Surface. Failure leaves the existing software framebuffer presenter in use.
- `libgdhost` loads the optional renderer with `dlopen` only when requested. It hands the SurfaceView native window to the bridge, then suppresses its software copy only while the renderer actually owns that surface.
- Surface creation/destruction, replacement, rotation and logical-display cropping are passed to the host bridge. Guest session exit shuts down the listener and releases the window references.
- The rootfs preparation step only installs the four matching guest Goldfish libraries and selects `qemu.gles=1` for API 24/25 (Android 7.0/7.1) 64-bit guests when the host preflight succeeded. It backs up original files and restores them when the option is disabled or unsupported. Other guest versions stay on `qemu.gles=0`.
- The guest and host C++ runtimes are packaged separately for their respective linker environments. The host renderer remains dynamically loaded, so its presence is not a hard dependency of the normal software display path.

The full host renderer and matched codec build have passed their dedicated CI stages in earlier runs. The newest CI run is rebuilding and validating the additional GuestView/rootfs/runtime wiring and APK. No APK has been installed on the Moto, no guest files have been changed on-device, and no live Android 7 guest GLES handshake/draw has yet been demonstrated. The feature remains experimental and off by default.

**Next acceptance gates:** complete the automatic APK build; verify ELF dependencies and package contents; test on an Android 7/7.1 64-bit guest with TalkBack enabled; confirm the guest connects over loopback and displays a known GLES clear/draw; then test Surface recreation, fold/crop changes, rotation, stop/restart, memory and thermal behaviour. Any failure must return to the existing software presenter without damaging the guest image.



## Android Emulator host-renderer smoke test (30 December 2026)

The automatic Android build workflow now also boots a disposable API 35 Google APIs x86_64 emulator with SwiftShader rendering. The test installs the existing ARM64 GuestDroid APK using the emulator's ARM native-translation support, launches a debug-only test intent, makes the normal `GuestView` Surface available, and calls the same JNI entry point used by the experimental Goldfish setting.

The smoke test passes only when the Android host renderer starts, attaches its `ANativeWindow`, and then reports a completed shutdown. It uses no guest root filesystem and changes no guest data. The emulator's data is disposable and separate from any physical phone.

**What this proves:** the ARM64 app can run in the CI emulator, Android EGL/GLES can initialise the in-process Goldfish host renderer, the real GuestView surface can be attached, and the host lifecycle can stop cleanly.

**What this does not yet prove:** no guest GLES client has connected, no Goldfish draw command has been sent, and no guest-produced frame has been confirmed. SwiftShader is a software renderer, so this is a protocol/host-integration test, not a benchmark of the Moto's PowerVR hardware.

The Moto G55 remains reserved for the final acceptance stage after the emulator path is stable. No repeated wipe/reinstall cycle is part of this development workflow.
