#!/bin/sh
# Runs only inside the disposable GitHub Actions Android Emulator.
# It checks ARM64 app translation, host EGL/GLES startup, ANativeWindow attach and clean stop.
set -eu

apk=${1:?Usage: run-goldfish-emulator-smoke.sh path/to/guestdroid.apk}
package=io.github.aaron_gh.guestdroid
action="$package.action.GOLDFISH_SMOKE"
fgs_action="$package.action.FOREGROUND_SERVICE_SMOKE"

[ -s "$apk" ] || { echo "GuestDroid emulator test APK is missing: $apk" >&2; exit 1; }

# The normal CI build intentionally remains unsigned without a persistent project key.
# Android requires signed packages, so sign only a disposable copy for this emulator run.
apksigner="${ANDROID_HOME:-$ANDROID_SDK_ROOT}/build-tools/35.0.0/apksigner"
if ! "$apksigner" verify "$apk" >/dev/null 2>&1; then
    temp_dir=${RUNNER_TEMP:-${TMPDIR:-/tmp}}
    test_keystore="$temp_dir/guestdroid-emulator-test.jks"
    test_apk="$temp_dir/guestdroid-emulator-test.apk"
    rm -f "$test_keystore" "$test_apk"
    keytool -genkeypair -noprompt -keystore "$test_keystore" -storetype JKS \
        -storepass guestdroid-test -keypass guestdroid-test -alias guestdroid-test \
        -dname "CN=GuestDroid Emulator Test Only" -keyalg RSA -keysize 2048 -validity 1
    "$apksigner" sign --ks "$test_keystore" --ks-pass pass:guestdroid-test \
        --key-pass pass:guestdroid-test --out "$test_apk" "$apk"
    apk="$test_apk"
    echo "Created a temporary emulator-only signed copy; the unsigned build output is unchanged."
fi

adb wait-for-device

sdk=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
expected_sdk=${EXPECTED_EMULATOR_API:-35}
[ "$sdk" = "$expected_sdk" ] || { echo "Expected API $expected_sdk emulator, got API $sdk" >&2; exit 1; }
bridge=$(adb shell getprop ro.dalvik.vm.native.bridge | tr -d '\r')
echo "Emulator SDK: $sdk"
echo "Android native bridge: ${bridge:-not reported}"

adb logcat -c
adb install -r "$apk"
adb shell am start -W -n "$package/.MainActivity" -a "$action"

attempt=0
logs=""
while [ "$attempt" -lt 45 ]; do
    marker_logs=$(adb logcat -d -s GuestDroidGoldfishSmoke:I)
    if printf '%s\n' "$marker_logs" | grep -q 'STOP=PASS'; then
        break
    fi
    if printf '%s\n' "$marker_logs" | grep -q 'RESULT=FAIL'; then
        break
    fi
    attempt=$((attempt + 1))
    sleep 1
done

# Capture all Android log tags once the test has completed so AOSP EGL and
# RenderServer startup diagnostics are not lost by filtering only our JNI tags.
logs=$(adb logcat -d -v brief)
printf '%s\n' "$logs" | grep -E 'GuestDroidGoldfishSmoke|Goldfish|OpenGL|EGL|RenderServer|FrameBuffer|RenderThread|HostConnection|TcpStream|GuestDroid' || true
printf '%s\n' "$logs" | grep -q 'RESULT=PASS_ATTACH' || {
    echo "Goldfish host renderer did not attach to the emulator Surface." >&2
    exit 1
}
printf '%s\n' "$logs" | grep -q 'GuestView ANativeWindow attached' || {
    echo "Native-window attachment was not confirmed by the host renderer." >&2
    exit 1
}
printf '%s\n' "$logs" | grep -q 'Renderer shutdown completed' || {
    echo "Goldfish renderer did not confirm a clean shutdown." >&2
    exit 1
}
printf '%s\n' "$logs" | grep -q 'STOP=PASS' || {
    echo "The Java-side renderer shutdown call did not complete." >&2
    exit 1
}

# Exercise GuestService's real foreground-service type without starting a guest.
adb shell am start -W -n "$package/.MainActivity" -a "$fgs_action"
attempt=0
fgs_logs=""
while [ "$attempt" -lt 30 ]; do
    fgs_logs=$(adb logcat -d -s GuestDroid:I)
    if printf '%s\n' "$fgs_logs" | grep -q 'FGS_COMPATIBILITY_STOP=PASS'; then
        break
    fi
    if printf '%s\n' "$fgs_logs" | grep -q 'FGS_COMPATIBILITY=FAIL'; then
        break
    fi
    attempt=$((attempt + 1))
    sleep 1
done
printf '%s\n' "$fgs_logs" | grep 'FGS_COMPATIBILITY' || true
printf '%s\n' "$fgs_logs" | grep -q 'FGS_COMPATIBILITY_START=PASS' || {
    echo "GuestDroid foreground service could not enter the foreground on API $sdk." >&2
    exit 1
}
printf '%s\n' "$fgs_logs" | grep -q 'FGS_COMPATIBILITY_STOP=PASS' || {
    echo "GuestDroid foreground service did not complete its clean stop on API $sdk." >&2
    exit 1
}

adb shell am force-stop "$package"
echo "Goldfish Android Emulator host lifecycle smoke test passed."
