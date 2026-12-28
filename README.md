# GuestDroid

GuestDroid runs a complete Android system, from Android 7.0 to Android 17, inside an app on an arm64 Android phone. The guest system runs without root access and without changes to the phone's own system. Each guest has its own apps, data and settings, and you can install several Android versions side by side.

GuestDroid is in development. Features and behavior may change.

## Features

- Android 7.0, 7.1 and 8.1 through 17 (API levels 24 to 37), from the arm64 system images that Google publishes for the Android Emulator.
- Three image types for each version, where Google offers them: AOSP (no Google apps), Google APIs (Google Play services) and Google Play (Google Play services and the Play Store, from Android 9).
- A full-screen guest display with touch input, a hardware keyboard and an on-screen keyboard.
- Audio output and audio input.
- The phone's network connection, battery state and clipboard.
- Vibration on Android 7.0, 7.1 and Android 11 and later.
- Screen rotation, and on foldable phones, the guest display size and fold posture follow the phone.
- Shared storage: each guest's internal shared storage appears in the Files app.
- USB devices attached to the phone, with your permission. This feature has not been tested with real hardware.
- A screen reader in each guest: TalkBack 5 on Android 7.0 and 7.1, and Backtalk on Android 8.1 and later.
- A labelled screen-reader action for opening the host-side Guest Menu while a guest runs.
- Guest display resolution profiles to trade image sharpness for lower software-rendering workload.
- Data-only backup and restore for each installed guest, with integrity checks and version matching.
- 16 KB page alignment for all native code.

## Requirements

- An arm64 phone with Android 12 or later.
- Enough free storage for the images you install. An image needs from about 1 GB to more than 4 GB, depending on the version and image type.
- On Android 12 and later, turn on Disable child process restrictions in Developer options. Without this setting, Android ends the guest system when its apps run more than 32 processes.

## Use GuestDroid

### Install an Android version

1. Open GuestDroid and choose Android Versions.
2. Choose a version, then choose an image type.
3. Read and accept the licence for Google's system image.

GuestDroid downloads the image and prepares it. If an installation fails or is cancelled, GuestDroid deletes the partial files.

### Start and stop a guest

- To start the installed version you chose, choose Start Guest. The guest display fills the screen.
- To open the Guest Menu, press and hold the volume down button. You can also choose Menu in the GuestDroid notification.
- To stop the guest, choose Stop Guest in the Guest Menu, or choose Stop Guest in the notification.

The first start of a version takes longer than later starts, because the guest system prepares its apps. On a slow phone, the first start of a recent version can take several minutes.

### Display performance and graphics

Open **Display Settings** from the main screen or the Guest Menu. The Performance, Balanced, More detail and Full resolution profiles set the guest framebuffer to 50%, 67%, 83% or 100% of the phone's maximum display dimensions. The host display scales the image to fit. Guest density is kept unchanged, so text and controls become physically larger and fewer items fit on screen. A lower resolution can reduce software-rendering work, at the cost of some sharpness. Changes apply after restarting the guest.

The phone GPU check creates a small OpenGL ES context from the GuestDroid app and reports the host EGL vendor, renderer and version. The **Start Host VirGL Renderer Test** action starts an optional Android-native VirGL service on a private socket. Both are host-side diagnostics only: the Android guest still uses software graphics until a compatible Mesa `virpipe` client is built and connected. See [GPU acceleration research and design](docs/GPU_ACCELERATION.md) for the renderer investigation.

### Guest Menu

The Guest Menu contains actions that the guest has no button for. A screen reader can open it by focusing the guest display and invoking the **Open Guest Menu** accessibility action. The same action is available from the GuestDroid notification; holding volume down remains a physical-key fallback.

The menu contains:

- Back, Home and Recent Apps
- Notifications and Quick Settings
- Power Menu
- Android Versions
- Restart Guest and Stop Guest

### Volume buttons

While a guest runs, the volume buttons change the guest's volume. Press and hold the volume down button to open the Guest Menu.

### Screen readers

GuestDroid installs a screen reader in each guest and turns it on. While a guest runs, the guest display supports SandFly direct touch, so touches go to the guest's own screen reader. The host-side display also exposes an **Open Guest Menu** accessibility action for session controls.

### Guest data backups

From **Android Versions**, choose an installed version and then **Back Up Guest Data** or **Restore Guest Data**. The guest must be stopped for either operation. Backups contain that guest's `/data` tree (installed user apps, app data, settings and shared storage), but not the Android system image. Restore accepts only a backup created for the same installed image ID, API level and system-image archive checksum.

The archive has a manifest and SHA-256 digest for each file. Restore checks every path, file size and digest in a private staging directory before replacing the existing guest data. The restore swap has a recovery marker so an interrupted replacement can be rolled back on the next guest start. Keep a separate copy of important backups; this feature is new and still needs device-level restore testing.

## Build GuestDroid

GuestDroid builds without Gradle, from shell scripts that use the Android SDK and NDK directly.

You need:

- macOS or Linux
- The Android SDK with build-tools, a platform, CMake and Ninja
- Android NDK 27.3.13750724
- A Java Development Kit
- Git, Meson, Ninja, pkg-config and Python 3 with Mako
- curl and patch

To build the APK:

1. Fetch PRoot and talloc into `third_party/`, as described in [native/proot/SOURCES.md](native/proot/SOURCES.md).
2. Build PRoot:

   ```
   native/proot/build.sh
   ```

3. Build the app:

   ```
   tools/build-apk.sh
   ```

The APK is `build/guestdroid.apk`. The build downloads the TalkBack 5 source from the google/talkback repository and the SVOX Pico source from the Android Open Source Project. It also builds the optional ARM64 VirGL host renderer by default. To skip that experimental component, set `GUESTDROID_BUILD_VIRGL=0` when running the build script. Skipping it does not enable guest GPU acceleration.

## How GuestDroid works

- **PRoot** runs the guest's programs with the guest's root file system, under the app's user ID. GuestDroid's patches to PRoot are in `native/proot/patches`.
- **gdsup** (`native/gdsup`) is a seccomp supervisor. It provides what the guest expects from the kernel and an app cannot open: a user-space Binder driver, the input devices, the display, netlink, BPF maps and ION memory.
- **gdstub** (`native/gdstub`) stands in for system services that need kernel features apps do not have, such as vold, netd and the DNS resolver.
- **The host app** (`app/`) downloads and installs images, shows the guest display, plays and records guest audio, and passes the phone's state to the guest.
- **Guest components** (`native/` and `guestapp/`) include the audio, display, gralloc, power, sensor and vibrator modules, the input method, the network agent and the fold posture overlay.

## Known limitations

- Android 8.1, 9 and 10 have no vibration.
- 32-bit ARM programs in a guest do not run.
- Signing in to Google Play in a guest has not been tested.
- The launcher on Android 17 can stop on a tablet-sized display.

## Licence

GuestDroid is free software: you can redistribute it and modify it under the terms of the GNU General Public License as published by the Free Software Foundation, either version 3 of the License or, at your option, any later version. See [LICENSE](LICENSE).

Third-party components keep their own licences.

## Third-party components

| Component | Licence |
|---|---|
| [PRoot](https://github.com/termux/proot) (Termux) | GPL-2.0-or-later |
| [talloc](https://talloc.samba.org) | LGPL-3.0-or-later |
| [TalkBack 5.0.7](https://github.com/google/talkback) | Apache-2.0 |
| SVOX Pico (Android Open Source Project) | Apache-2.0 |
| Android Open Source Project headers (`native/aosp-include*`) | Apache-2.0 |

Android system images are downloaded from Google when you install a version, under the licence terms that Google provides with each image.
