# GuestDroid VirGL host renderer build

GuestDroid vendors Android build adaptations based on DroidNative's Android-hosted
VirGL implementation. Source projects remain separately licensed.

Pinned inputs:
- virglrenderer 1.3.0, Git commit `ca50e008863837e094747a69974dde3ae148aeaa` (the upstream 1.3.0 tag commit mirrored by ChromiumOS).
- libepoxy 1.5.10, Git commit `c84bc9459357a40e46e2fec0408d04fbdde2c973` (the upstream 1.5.10 release tag commit).
- Android NDK 27.3.13750724, ARM64, API 31.

Both repositories are fetched at their exact commit IDs and verified before building. The patches enable EGL on Android, add an ashmem fallback and adapt Mesa OS
detection for this server build. They are adapted from DroidNative's patches at
commit `fa591010d6e33adbf5a79178b874fd4abdc58931`:
https://github.com/DroidNative/DroidNativeApp/tree/fa591010d6e33adbf5a79178b874fd4abdc58931/native-host/patches/virglrenderer

Only the host server is built here. The Android guest's Mesa virpipe client is
not yet available, so this binary alone cannot accelerate a guest.
