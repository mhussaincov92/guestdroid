#!/bin/sh
# Builds TalkBack 5.0.7 (AOSP flavour, com.android.talkback; Apache 2.0, google/talkback commit
# 12bdf20, minSdk 16, targetSdk 24) without Gradle into $1: the newest open-source TalkBack that
# runs on Android 7.0 and 7.1 (later sources need Android 8.0). The Play services check in the
# settings is removed.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
out=${1:-$root/build/talkback5}
sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
bt=$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)
plat=$(ls -d "$sdk"/platforms/android-* | sort -V | tail -1)
commit=12bdf2063e121a021f050c94cf5ebb2489c8af8a
dl=$root/build/talkback5
maven=https://dl.google.com/dl/android/maven2/com/android/support
mkdir -p "$dl" "$out"
[ -s "$dl/src.tar.gz" ] || curl -sfL -o "$dl/src.tar.gz" "https://codeload.github.com/google/talkback/tar.gz/$commit"
[ -s "$dl/support-v4.aar" ] || curl -sfL -o "$dl/support-v4.aar" "$maven/support-v4/24.0.0/support-v4-24.0.0.aar"
[ -s "$dl/support-annotations.jar" ] || curl -sfL -o "$dl/support-annotations.jar" "$maven/support-annotations/24.0.0/support-annotations-24.0.0.jar"

w=$(mktemp -d)
tar xzf "$dl/src.tar.gz" -C "$w"
s="$w/talkback-$commit/src"
mkdir -p "$w/aar" "$w/res" "$w/gen" "$w/classes"
(cd "$w/aar" && unzip -q "$dl/support-v4.aar")
libs="$w/aar/classes.jar $dl/support-annotations.jar $(ls "$w"/aar/libs/*.jar 2>/dev/null || true)"
cp="$plat/android.jar:$(echo $libs | tr ' ' :)"

# Use the platform's in-place sed syntax (BSD sed on macOS, GNU sed on Linux).
inplace_sed() {
	if sed --version >/dev/null 2>&1; then
		sed -i "$@"
	else
		sed -i '' "$@"
	fi
}
# No Play services: the Play Store entry in the settings is always removed.
inplace_sed -e '/import com.google.android.gms/d' \
	-e 's/GooglePlayServicesUtil.isGooglePlayServicesAvailable(activity)/true/' \
	-e '/^ *!= ConnectionResult.SUCCESS) {/s/!= ConnectionResult.SUCCESS//' \
	"$s/main/java/com/android/talkback/TalkBackPreferencesActivity.java"
# Upstream typo (a comment without its "<"), and what Gradle would generate.
inplace_sed 's/^    !-- ActionBar styles -->/    <!-- ActionBar styles -->/' "$s/main/res/values-v21/styles.xml"
mkdir -p "$w/gen/com/android/talkback"
printf 'package com.android.talkback;\npublic final class BuildConfig {\n    public static final String APPLICATION_ID = "com.android.talkback";\n    public static final boolean DEBUG = false;\n}\n' \
	> "$w/gen/com/android/talkback/BuildConfig.java"
inplace_sed 's/\${applicationId}/com.android.talkback/g' "$s/main/AndroidManifest.xml"
awk '/<meta-data/ { buf = $0; getline; if ($0 ~ /com.google.android.gms.version/) { getline; next } print buf } { print }' \
	"$s/main/AndroidManifest.xml" > "$w/AndroidManifest.xml"

"$bt/aapt2" compile -o "$w/res/main.zip" --dir "$s/main/res"
"$bt/aapt2" link -o "$w/base.apk" --manifest "$w/AndroidManifest.xml" -I "$plat/android.jar" \
	--min-sdk-version 16 --target-sdk-version 24 --version-code 50007000 --version-name 5.0.7_aosp \
	--java "$w/gen" --auto-add-overlay "$w/res/main.zip" 2>&1 | grep -v "^warn: removing resource" || true
[ -s "$w/base.apk" ]
javac -source 8 -target 8 -nowarn -encoding UTF-8 -d "$w/classes" -classpath "$cp" \
	$(find "$s/main/java" "$s/aosp/java" "$w/gen" -name '*.java') 2>&1 | grep -v "^Note:" || true
[ -s "$w/classes/com/google/android/marvin/talkback/TalkBackService.class" ]
"$bt/d8" --min-api 16 --lib "$plat/android.jar" --output "$w" \
	$(find "$w/classes" -name '*.class') $libs 2>&1 | grep -E "^Error|error:" || true
(cd "$w" && zip -q base.apk classes*.dex)
"$bt/zipalign" -f -p 4 "$w/base.apk" "$w/aligned.apk"
key=$root/build/talkback5/key.jks
[ -s "$key" ] || keytool -genkeypair -keystore "$key" -storepass guestdroid -keypass guestdroid -alias tb \
	-keyalg RSA -keysize 2048 -validity 10000 -dname "CN=GuestDroid TalkBack 5" >/dev/null 2>&1
"$bt/apksigner" sign --v4-signing-enabled false --ks "$key" --ks-pass pass:guestdroid --out "$out/TalkBack5.apk" "$w/aligned.apk"
rm -rf "$w"
echo "Built $out/TalkBack5.apk"
