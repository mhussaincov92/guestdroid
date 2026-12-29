#!/bin/sh
# Build the in-process Android EGL/GLES host renderer and ANativeWindow adapter.
set -eu

root=$(cd "$(dirname "$0")/../.." && pwd)
build="$root/build/goldfish"
source="$build/platform-development"
revision=5cba0d859ea71756ff944e21816ecfe7083fb9bb
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}
ndk=${ANDROID_NDK:-$sdk/ndk/27.3.13750724}

[ -d "$source/.git" ] || { echo "Pinned AOSP source checkout missing: $source" >&2; exit 1; }
[ "$(git -C "$source" rev-parse HEAD)" = "$revision" ] || {
    echo "AOSP source revision mismatch" >&2
    exit 1
}
[ -d "$ndk" ] || { echo "Android NDK not found: $ndk" >&2; exit 1; }

case "$(uname -s)-$(uname -m)" in
    Linux-x86_64|Linux-aarch64|Linux-arm64) host=linux-x86_64 ;;
    Darwin-x86_64) host=darwin-x86_64 ;;
    Darwin-arm64|Darwin-aarch64) host=darwin-arm64 ;;
    *) echo "Unsupported NDK host: $(uname -s)-$(uname -m)" >&2; exit 1 ;;
esac

tc="$ndk/toolchains/llvm/prebuilt/$host/bin"
cxx="$tc/aarch64-linux-android31-clang++"
ar="$tc/llvm-ar"
readelf="$tc/llvm-readelf"
for tool in "$cxx" "$ar" "$readelf"; do
    [ -x "$tool" ] || { echo "Required NDK tool missing: $tool" >&2; exit 1; }
done

opengl="$source/tools/emulator/opengl"
common="$opengl/shared/OpenglCodecCommon"
osutils="$opengl/shared/OpenglOsUtils"
host_root="$opengl/host"
renderer="$host_root/libs/libOpenglRender"
host_include="$host_root/include"
host_lib="$build/host-decoders"
gen="$build/codecs/generated/host"
compat="$root/native/goldfish/compat"
android_adapter="$root/native/goldfish/android/NativeAndroidSubWindow.cpp"
output="$build/host-renderer"
objects="$build/renderer-objects"
mkdir -p "$output" "$objects"

for library in \
    "$host_lib/libOpenglCodecCommonHost.a" \
    "$host_lib/libGLESv1_dec.a" \
    "$host_lib/libGLESv2_dec.a" \
    "$host_lib/lib_renderControl_dec.a"; do
    [ -s "$library" ] || { echo "Required matched host decoder archive missing: $library" >&2; exit 1; }
done
[ -s "$android_adapter" ] || { echo "Android native-window adapter missing" >&2; exit 1; }
[ -s "$opengl/system/GLESv1_enc/gl_types.h" ] || { echo "Pinned Goldfish GL type header missing" >&2; exit 1; }

includes="-I$compat -I$common -I$osutils -I$host_include -I$host_include/libOpenglRender -I$opengl/system/GLESv1_enc -I$opengl/system/GLESv2_enc -I$opengl/system/renderControl_enc -I$renderer -I$renderer/../GLESv1_dec -I$renderer/../GLESv2_dec -I$renderer/../renderControl_dec -I$gen/gl -I$gen/gl2 -I$gen/renderControl"
flags="-std=c++17 -O2 -fPIC -DWITH_GLES2 -DHAVE_ANDROID_OS=0 -include $compat/cutils/log.h -Wno-unused-parameter -Wno-unused-function"

compile() {
    name="$1"
    input="$2"
    output_obj="$objects/$name.o"
    # These generated include arguments contain only repository paths without spaces.
    # shellcheck disable=SC2086
    "$cxx" $flags $includes -c "$input" -o "$output_obj"
}

# The renderer backend is built for Android's Bionic EGL/GLES and the app's own
# ANativeWindow. The old Linux/X11 NativeLinuxSubWindow is deliberately excluded.
for file in \
    ColorBuffer.cpp \
    EGLDispatch.cpp \
    FBConfig.cpp \
    FrameBuffer.cpp \
    GLDispatch.cpp \
    GL2Dispatch.cpp \
    RenderContext.cpp \
    WindowSurface.cpp \
    RenderControl.cpp \
    ThreadInfo.cpp \
    RenderThread.cpp \
    ReadBuffer.cpp \
    RenderServer.cpp \
    render_api.cpp; do
    name=${file%.cpp}
    compile "renderer-$name" "$renderer/$file"
done

compile android-native-subwindow "$android_adapter"
compile goldfish-renderer-bridge "$root/native/goldfish/android/GoldfishRendererBridge.cpp"
compile os-dyn-library "$osutils/osDynLibrary.cpp"
compile os-thread "$osutils/osThreadUnix.cpp"

# Static codec archives are linked as a group because decoder and common state
# have mutual references in this generation of Goldfish's generated code.
"$cxx" -shared -Wl,-z,max-page-size=16384 -Wl,-soname,libguestdroid_goldfish_host.so \
    -Wl,--no-undefined \
    -o "$output/libguestdroid_goldfish_host.so" \
    "$objects/"*.o \
    -Wl,--start-group \
    "$host_lib/libGLESv1_dec.a" \
    "$host_lib/libGLESv2_dec.a" \
    "$host_lib/lib_renderControl_dec.a" \
    "$host_lib/libOpenglCodecCommonHost.a" \
    -Wl,--end-group \
    -landroid -ldl -llog -pthread

runtime="$ndk/toolchains/llvm/prebuilt/$host/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so"
[ -s "$runtime" ] || { echo "NDK shared C++ runtime missing: $runtime" >&2; exit 1; }
cp "$runtime" "$output/libc++_shared.so"
header=$("$readelf" -h "$output/libguestdroid_goldfish_host.so")
echo "$header" | grep -q "Class:.*ELF64"
echo "$header" | grep -q "Machine:.*AArch64"
dynamic=$("$readelf" -d "$output/libguestdroid_goldfish_host.so")
if echo "$dynamic" | grep -q "libc++_shared.so"; then
    echo "Host renderer uses the packaged Android C++ shared runtime."
else
    echo "Host renderer does not require the C++ shared runtime; a copy is packaged for the guest codecs."
fi
if echo "$dynamic" | grep -Eqi 'X11|libGL\.so'; then
    echo "Host renderer unexpectedly depends on desktop X11/OpenGL" >&2
    exit 1
fi

echo "Built Android ARM64 in-process Goldfish renderer: $output/libguestdroid_goldfish_host.so"
echo "It uses public EGL/GLES and the ANativeWindow adapter, and retains the loopback-only listener."
echo "The opt-in GuestView bridge is packaged, but remains disabled by default pending real-device guest-frame validation."
