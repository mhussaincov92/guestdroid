#!/bin/sh
# Minimum-host-API compatibility check. Starts GuestService with the real
# foreground type flags, then stops it; it never starts a guest or edits guest data.
set -eu

apk=${1:?Usage: run-android-host-compat-smoke.sh path/to/guestdroid.apk}
package=io.github.aaron_gh.guestdroid
action="$package.action.FOREGROUND_SERVICE_SMOKE"
expected_sdk=${EXPECTED_EMULATOR_API:-31}

[ -s "$apk" ] || { echo "GuestDroid compatibility test APK is missing: $apk" >&2; exit 1; }

# Sign only a disposable copy; the normal build output remains unsigned.
apksigner="${ANDROID_HOME:-$ANDROID_SDK_ROOT}/build-tools/35.0.0/apksigner"
if ! "$apksigner" verify "$apk" >/dev/null 2>&1; then
    temp_dir=${RUNNER_TEMP:-${TMPDIR:-/tmp}}
    test_keystore="$temp_dir/guestdroid-api-compat-test.jks"
    test_apk="$temp_dir/guestdroid-api-compat-test.apk"
    rm -f "$test_keystore" "$test_apk"
    keytool -genkeypair -noprompt -keystore "$test_keystore" -storetype JKS \
        -storepass guestdroid-test -keypass guestdroid-test -alias guestdroid-test \
        -dname "CN=GuestDroid API Compatibility Test Only" -keyalg RSA -keysize 2048 -validity 1
    "$apksigner" sign --ks "$test_keystore" --ks-pass pass:guestdroid-test \
        --key-pass pass:guestdroid-test --out "$test_apk" "$apk"
    apk="$test_apk"
fi

adb wait-for-device
sdk=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
[ "$sdk" = "$expected_sdk" ] || {
    echo "Expected Android API $expected_sdk emulator, got API $sdk." >&2
    exit 1
}
echo "Minimum host compatibility emulator API: $sdk"
echo "ARM native bridge: $(adb shell getprop ro.dalvik.vm.native.bridge | tr -d '\r')"

adb logcat -c
adb install -r "$apk"
adb shell am start -W -n "$package/.MainActivity" -a "$action"

attempt=0
logs=""
while [ "$attempt" -lt 30 ]; do
    logs=$(adb logcat -d -s GuestDroid:V)
    if printf '%s\n' "$logs" | grep -q 'FGS_COMPATIBILITY_STOP=PASS'; then
        break
    fi
    if printf '%s\n' "$logs" | grep -q 'FGS_COMPATIBILITY=FAIL'; then
        break
    fi
    attempt=$((attempt + 1))
    sleep 1
done

printf '%s\n' "$logs" | grep 'FGS_COMPATIBILITY' || true
printf '%s\n' "$logs" | grep -q 'FGS_COMPATIBILITY_START=PASS' || {
    echo "GuestDroid could not promote GuestService on Android API $sdk." >&2
    exit 1
}
printf '%s\n' "$logs" | grep -q 'FGS_COMPATIBILITY_STOP=PASS' || {
    echo "GuestDroid did not stop GuestService cleanly on Android API $sdk." >&2
    exit 1
}

adb shell am force-stop "$package"
echo "GuestDroid minimum-host API $sdk foreground-service compatibility test passed."
