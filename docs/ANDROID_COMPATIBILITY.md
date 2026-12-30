# Android compatibility and test coverage

GuestDroid has two Android versions to keep separate:

- **Host Android** is the Android installation running the GuestDroid app on a phone.
- **Guest Android** is the Android system image running inside GuestDroid.

Their compatibility limits are different. Passing a host emulator test does not mean every guest Android release has the same graphics support.

## Host Android: the phone running GuestDroid

The app manifest currently declares:

- Minimum host API: **31 (Android 12)**.
- Target API: **35 (Android 15)**.
- The native ARM64 libraries are built against Android NDK API 31.

The declared minimum is therefore Android 12. This is the app's intended installation floor; it does not mean every OEM device from API 31 upward has already been tested.

### Current CI coverage

The Android Emulator CI currently uses two host images:

- Android **API 31** (Android 12): minimum-version foreground-service start/stop test using the real GuestService flags. This lane installs and launches GuestDroid, promotes GuestService to the foreground, verifies the start/stop markers, and stops the app. It does not start or change any guest image.
- Android **API 35** (Android 15): Goldfish renderer and native-window lifecycle test using host-GPU graphics mode (the earlier SwiftShader lane booted and installed the app but did not expose the EGL/GLES image extensions required by the Goldfish server).
- Both use an x86_64 Google APIs emulator and the ARM64 GuestDroid APK through the emulator's ARM64 native bridge.

The SwiftShader attempt reached GuestDroid's renderer and reported GL_OES_EGL_image=0 and EGL_KHR_gl_texture_2D_image=0 from the EGL interface visible to the app. CI is now trying the emulator's host-GPU backend rather than weakening the renderer's extension checks. This still does not establish compatibility with all host API levels or with real manufacturer GPU drivers.

### Android 12 service lifecycle needs its own check

The manifest declares GuestService with the specialUse foreground-service type. Android added that type in API 34. The emulator smoke test now has a separate debug-only action that starts GuestService with the exact same foreground-service type flags as normal operation, verifies foreground promotion, and immediately stops it without starting a guest or touching an installed guest image. The test is parameterised with EXPECTED_EMULATOR_API, so an API 31 matrix lane can exercise this service lifecycle on Android 12 as well as newer platform lanes. Do not treat a passing surface test as complete API 31 app validation until that lane passes.

### Recommended host emulator matrix

Once the API 35 Goldfish renderer startup smoke test passes, extend the same smoke test across:

| Host API | Android version | Why it belongs |
| --- | --- | --- |
| 31 | Android 12 | Minimum version declared by the app |
| 34 | Android 14 | Earlier supported platform checkpoint |
| 36 | Android 16 | Matches the Android generation on the Moto G55 |
| 37 | Android 17 | Current major Android release |

Keep the same ARM64 app package and x86_64 emulator/native-bridge arrangement for each lane. The purpose is to catch Android framework, linker, EGL and ANativeWindow differences without repeatedly installing test builds on a physical phone.

The API 31 service-only lane and API 35 graphics lane are now in CI. API 34, 36 and 37 remain planned extensions. Passing emulator lanes do not substitute for testing an OEM GPU driver.

## Guest Android: the system image inside GuestDroid

The experimental Goldfish guest encoder installation is deliberately limited to **64-bit Android 7.0 (API 24) and Android 7.1 (API 25)**.

The rootfs installer checks the guest API level and requires all matching ARM64 encoder libraries before it changes anything. Unsupported guest versions do not receive these Android 7 libraries. The original guest files are restored when Goldfish is disabled or the guest version is unsupported.

Other guest Android releases keep their existing graphics path. In particular, this change must not copy Android 7 Goldfish libraries into Android 8 or later guest images.

The rootfs regression tests should continue to cover:
- API 24: eligible guest image install and restore.
- API 25: eligible guest image install and incomplete-package rollback.
- A newer API such as 29: unsupported image leaves the original files alone.

## What the emulator cannot prove

The current CI emulator uses SwiftShader, which is a software graphics implementation. It can test the EGL/GLES API path and renderer lifecycle, but it cannot reproduce a phone manufacturer's exact GPU driver, buffer handling or display hardware.

Physical-device validation remains a final acceptance stage only, after the emulator can start the renderer and a real guest sends a GLES draw that is displayed. Until then the Goldfish option remains off by default and the ordinary software presenter remains the fallback.
