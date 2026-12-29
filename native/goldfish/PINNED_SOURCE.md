# Goldfish GLES transport source pin

GuestDroid's first Goldfish transport port uses one matched AOSP source snapshot for both ends:

- Repository: `https://android.googlesource.com/platform/development`
- Commit: `5cba0d859ea71756ff944e21816ecfe7083fb9bb`
- Guest client: `tools/emulator/opengl/system/OpenglSystemCommon/HostConnection.cpp`
- Host listener: `tools/emulator/opengl/host/libs/libOpenglRender/RenderServer.cpp`
- Shared stream: `tools/emulator/opengl/shared/OpenglCodecCommon/TcpStream.cpp` and `TcpStream.h`

The source pair uses the same stream preamble: the guest writes a zero-valued 32-bit `clientFlags` field immediately after connecting, and the host reads that exact field before creating a `RenderThread`. The guest's original build selects the QEMU pipe, so GuestDroid's patch selects TCP and redirects the connection to `127.0.0.1:22468`. The host patch explicitly asks the AOSP `TcpStream` listener to bind to localhost only.

The upstream `TcpStream.h` default for `localhost_only` is already `true`; the explicit argument in GuestDroid's patch makes the security boundary visible at the call site rather than relying on a default parameter.

## Scope of this first build

`build.sh` checks out and patches this exact AOSP source commit, verifies both ends still agree on the four-byte handshake and loopback binding, and runs a native TCP handshake smoke test. This establishes the matched transport source pair and tests the wire preamble. It does **not** yet build the complete `libOpenglRender` GLES decoder or turn on guest GPU rendering. The Android host renderer still needs its X11 subwindow port replaced with an `ANativeWindow` implementation, and its platform-only dependencies need an NDK-compatible build.

The current GuestDroid software renderer remains the only active guest display path until those remaining components and a real GLES draw test are complete.
