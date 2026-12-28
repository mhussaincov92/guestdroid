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
rm -rf "$out" && mkdir -p "$out/lib/arm64-v8a" "$out/gen" "$out/classes" "$out/assets"

if [ "${GUESTDROID_BUILD_VIRGL:-1}" = "1" ]; then
    "$root/native/virgl/build.sh"
    test -s "$root/build/virgl/libvirgl-server.so"
    cp "$root/build/virgl/libvirgl-server.so" "$out/lib/arm64-v8a/libvirgl-server.so"
fi
"$root/native/gdsup/build.sh" "$out/bin" >/dev/null
cp "$out/bin/gdsup" "$out/lib/arm64-v8a/libgdsup.so"
cp "$proot/libproot.so" "$proot/libproot-loader.so" "$out/lib/arm64-v8a/"
"$cc" -Wl,-z,max-page-size=16384 -shared -fPIC -O2 -Wall -Wextra -Wno-unused-parameter -o "$out/lib/arm64-v8a/libgdhost.so" \
	"$root/app/jni/gdhost.c" "$root/app/jni/ext4.c" "$root/app/jni/erofs.c" -landroid -lnativewindow -llog -laaudio
cp "$root/tools/gd-run.sh" "$root/tools/prepare-rootfs.sh" "$root/tools/vintf-kernel.awk" "$out/assets/"
"$root/native/build-guest.sh" "$out/assets/guest/bin" "$out/assets/guest/lib" >/dev/null

"$bt/aapt2" compile --dir "$root/app/res" -o "$out/res.zip"
"$bt/aapt2" link -o "$out/base.apk" --manifest "$root/app/AndroidManifest.xml" -I "$plat/android.jar" \
	--java "$out/gen" -A "$out/assets" "$out/res.zip"
javac -source 11 -target 11 -nowarn -d "$out/classes" -classpath "$plat/android.jar" \
	$(find "$root/app/java" "$out/gen" -name '*.java')
"$bt/d8" --min-api 31 --lib "$plat/android.jar" --output "$out" $(find "$out/classes" -name '*.class')
(cd "$out" && zip -q base.apk classes.dex && zip -q -r base.apk lib)
"$bt/zipalign" -f -P 16 4 "$out/base.apk" "$out/aligned.apk"
"$bt/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --out "$root/build/guestdroid.apk" "$out/aligned.apk"
echo "Built $root/build/guestdroid.apk"
