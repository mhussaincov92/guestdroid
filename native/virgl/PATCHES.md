# GuestDroid VirGL host renderer build

GuestDroid vendors Android build adaptations based on DroidNative's Android-hosted
VirGL implementation. Source projects remain separately licensed.

Pinned inputs:
- virglrenderer 1.3.0 from the plain `1.3.0` GitLab tag, SHA-256 `065bc56e89e6f631f96101cd62eba0748e48eb888b434edc86e89d05395e76f3` (Buildroot's published package hash and source URL: https://gitlab.freedesktop.org/virgl/virglrenderer/-/archive/1.3.0/virglrenderer-1.3.0.tar.gz; see Buildroot's 16 May 2026 package submission).
- libepoxy 1.5.10, SHA-256 `a7ced37f4102b745ac86d6a70a9da399cc139ff168ba6b8002b4d8d43c900c15`
- Android NDK 27.3.13750724, ARM64, API 31.

The patches enable EGL on Android, add an ashmem fallback and adapt Mesa OS
detection for this server build. They are adapted from DroidNative's patches at
commit `fa591010d6e33adbf5a79178b874fd4abdc58931`:
https://github.com/DroidNative/DroidNativeApp/tree/fa591010d6e33adbf5a79178b874fd4abdc58931/native-host/patches/virglrenderer

Only the host server is built here. The Android guest's Mesa virpipe client is
not yet available, so this binary alone cannot accelerate a guest.
