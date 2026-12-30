#!/bin/sh
# Runs only inside the disposable GitHub Actions Android Emulator.
# It checks ARM64 app translation, host EGL/GLES startup, ANativeWindow attach and clean stop.
set -eu

apk=${1:?Usage: run-goldfish-emulator-smoke.sh path/to/guestdroid.apk}
package=io.github.aaron_gh.guestdroid
action="$package.action.GOLDFISH_SMOKE"

[ -s "$apk" ] || { echo "GuestDroid emulator test APK is missing: $apk" >&2; exit 1; }
adb wait-for-device

sdk=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
[ "$sdk" = "35" ] || { echo "Expected API 35 emulator, got API $sdk" >&2; exit 1; }
bridge=$(adb shell getprop ro.dalvik.vm.native.bridge | tr -d '\r')
echo "Emulator SDK: $sdk"
echo "Android native bridge: ${bridge:-not reported}"

adb logcat -c
adb install -r "$apk"
adb shell am start -W -n "$package/.MainActivity" -a "$action"

attempt=0
logs=""
while [ "$attempt" -lt 45 ]; do
    logs=$(adb logcat -d -s GuestDroidGoldfishSmoke:I GuestDroidGoldfish:I)
    if printf '%s\n' "$logs" | grep -q 'STOP=PASS'; then
        break
    fi
    if printf '%s\n' "$logs" | grep -q 'RESULT=FAIL'; then
        break
    fi
    attempt=$((attempt + 1))
    sleep 1
done

printf '%s\n' "$logs"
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

adb shell am force-stop "$package"
echo "Goldfish Android Emulator host lifecycle smoke test passed."
