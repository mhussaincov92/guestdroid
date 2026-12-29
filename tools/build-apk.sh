#!/bin/sh
# Builds the GuestDroid test APK without Gradle: aapt2, javac, d8 and the NDK.
# Native libraries: gdsup, proot (native/proot/build.sh output) and libgdhost (app/jni).
# Assets: launch scripts and the guest-side programs and HAL modules (native/build-guest.sh).
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
ndk=${ANDROID_NDK:-$sdk/ndk/27.3.13750724}
bt=$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)
plat=$(ls -d "$sdk"/platforms/android-* | sort -V | tail -1)
cc=$(ls -d "$ndk"/toolchains/llvm/prebuilt/* | head -1)/bin/aarch64-linux-android31-clang
proot=${PROOT_LIBS:-$root/build/proot-libs}
out=$root/build/apk
mkdir -p "$root/build"
rm -f "$root/build/guestdroid.apk" "$root/build/guestdroid-unsigned.apk"
rm -rf "$out" && mkdir -p "$out/lib/arm64-v8a" "$out/gen" "$out/classes" "$out/assets"

# Goldfish's guest client codecs and Android host renderer must come from one pinned AOSP revision.
goldfish_host="$root/build/goldfish/host-renderer/libguestdroid_goldfish_host.so"
goldfish_guest="$root/build/goldfish/guest-libs"
if [ ! -s "$goldfish_host" ] || [ ! -s "$goldfish_guest/libGLESv1_enc.so" ] \
        || [ ! -s "$goldfish_guest/libGLESv2_enc.so" ] \
        || [ ! -s "$goldfish_guest/lib_renderControl_enc.so" ] \
        || [ ! -s "$goldfish_guest/libOpenglSystemCommon.so" ] \
        || [ ! -s "$goldfish_guest/libc++_shared.so" ] \
        || [ ! -s "$root/build/goldfish/host-renderer/libc++_shared.so" ]; then
    sh "$root/tests/run-goldfish-transport-tests.sh"
    sh "$root/native/goldfish/build-host-renderer.sh"
fi
test -s "$goldfish_host"
cp "$goldfish_host" "$out/lib/arm64-v8a/libguestdroid_goldfish_host.so"
cp "$root/build/goldfish/host-renderer/libc++_shared.so" "$out/lib/arm64-v8a/libc++_shared.so"

if [ "${GUESTDROID_BUILD_VIRGL:-1}" = "1" ]; then
    "$root/native/virgl/build.sh"
    test -s "$root/build/virgl/libvirgl-server.so"
    cp "$root/build/virgl/libvirgl-server.so" "$out/lib/arm64-v8a/libvirgl-server.so"
fi
"$root/native/gdsup/build.sh" "$out/bin" >/dev/null
cp "$out/bin/gdsup" "$out/lib/arm64-v8a/libgdsup.so"
cp "$proot/libproot.so" "$proot/libproot-loader.so" "$out/lib/arm64-v8a/"
"$cc" -Wl,-z,max-page-size=16384 -shared -fPIC -O2 -Wall -Wextra -Wno-unused-parameter \
	-o "$out/lib/arm64-v8a/libgdhost.so" \
	"$root/app/jni/gdhost.c" "$root/app/jni/ext4.c" "$root/app/jni/erofs.c" -landroid -lnativewindow -llog -laaudio -ldl
cp "$root/tools/gd-run.sh" "$root/tools/prepare-rootfs.sh" "$root/tools/vintf-kernel.awk" "$out/assets/"
cp "$root/tools/configure-goldfish-rootfs.sh" "$out/assets/"
"$root/native/build-guest.sh" "$out/assets/guest/bin" "$out/assets/guest/lib" >/dev/null
# installGuestFiles copies these flat guest/lib assets into the extracted system's .gd/lib.
cp "$goldfish_guest/libGLESv1_enc.so" "$goldfish_guest/libGLESv2_enc.so" \
    "$goldfish_guest/lib_renderControl_enc.so" "$goldfish_guest/libOpenglSystemCommon.so" \
    "$out/assets/guest/lib/"
cp "$goldfish_guest/libc++_shared.so" "$out/assets/guest/lib/"

"$bt/aapt2" compile --dir "$root/app/res" -o "$out/res.zip"
"$bt/aapt2" link -o "$out/base.apk" --manifest "$root/app/AndroidManifest.xml" -I "$plat/android.jar" \
	--java "$out/gen" -A "$out/assets" "$out/res.zip"
javac -source 11 -target 11 -nowarn -d "$out/classes" -classpath "$plat/android.jar" \
	$(find "$root/app/java" "$out/gen" -name '*.java')
"$bt/d8" --min-api 31 --lib "$plat/android.jar" --output "$out" $(find "$out/classes" -name '*.class')
(cd "$out" && zip -q base.apk classes.dex && zip -q -r base.apk lib)
"$bt/zipalign" -f -P 16 4 "$out/base.apk" "$out/aligned.apk"

# CI without a persistent key must never emit a newly signed APK under a throwaway
# certificate. Keep the package buildable and verifiable, but make the unsigned output
# deliberately distinct so it cannot be mistaken for an install-ready update.
if [ "${GUESTDROID_UNSIGNED:-0}" = "1" ]; then
    cp "$out/aligned.apk" "$root/build/guestdroid-unsigned.apk"
    echo "Built unsigned verification APK: $root/build/guestdroid-unsigned.apk"
    exit 0
fi

keystore=${GUESTDROID_KEYSTORE:-$HOME/.android/debug.keystore}
key_alias=${GUESTDROID_KEY_ALIAS:-androiddebugkey}
store_password=${GUESTDROID_KEYSTORE_PASSWORD:-android}
key_password=${GUESTDROID_KEY_PASSWORD:-$store_password}
if [ ! -f "$keystore" ]; then
    echo "Signing keystore not found: $keystore" >&2
    echo "Set GUESTDROID_KEYSTORE or use GUESTDROID_UNSIGNED=1 for a build-only APK." >&2
    exit 1
fi

"$bt/apksigner" sign --ks "$keystore" --ks-key-alias "$key_alias" \
    --ks-pass "pass:$store_password" --key-pass "pass:$key_password" \
    --out "$root/build/guestdroid.apk" "$out/aligned.apk"
echo "Built signed APK: $root/build/guestdroid.apk"
