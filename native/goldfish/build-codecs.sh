#!/bin/sh
# Generate and cross-build the matched Goldfish GLES 1, GLES 2 and render-control codecs.
# Guest shared libraries target Android 7's arm64 userspace (API 24); host decoders target API 31.
set -eu

root=$(cd "$(dirname "$0")/../.." && pwd)
build="$root/build/goldfish"
source="$build/platform-development"
revision=5cba0d859ea71756ff944e21816ecfe7083fb9bb
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}
ndk=${ANDROID_NDK:-$sdk/ndk/27.3.13750724}

[ -d "$source/.git" ] || { echo "Pinned AOSP source checkout is missing: $source" >&2; exit 1; }
actual=$(git -C "$source" rev-parse HEAD)
[ "$actual" = "$revision" ] || { echo "AOSP source revision mismatch: $actual" >&2; exit 1; }
[ -d "$ndk" ] || { echo "Android NDK not found: $ndk" >&2; exit 1; }

case "$(uname -s)-$(uname -m)" in
    Linux-x86_64|Linux-aarch64|Linux-arm64) host=linux-x86_64 ;;
    Darwin-x86_64) host=darwin-x86_64 ;;
    Darwin-arm64|Darwin-aarch64) host=darwin-arm64 ;;
    *) echo "Unsupported NDK host: $(uname -s)-$(uname -m)" >&2; exit 1 ;;
esac

tc="$ndk/toolchains/llvm/prebuilt/$host/bin"
guest_cxx="$tc/aarch64-linux-android24-clang++"
host_cxx="$tc/aarch64-linux-android31-clang++"
ar="$tc/llvm-ar"
readelf="$tc/llvm-readelf"
for tool in "$guest_cxx" "$host_cxx" "$ar" "$readelf"; do
    [ -x "$tool" ] || { echo "Required NDK tool missing: $tool" >&2; exit 1; }
done

opengl="$source/tools/emulator/opengl"
emugen_src="$opengl/host/tools/emugen"
common="$opengl/shared/OpenglCodecCommon"
osutils="$opengl/shared/OpenglOsUtils"
guest_system="$opengl/system"
host_libs="$opengl/host/libs"
host_include="$opengl/host/include/libOpenglRender"
compat="$root/native/goldfish/compat"

out="$build/codecs"
gen="$out/generated"
guest_obj="$out/guest-objects"
host_obj="$out/host-objects"
guest_lib="$build/guest-libs"
host_lib="$build/host-decoders"
rm -rf "$out" "$guest_lib" "$host_lib"
mkdir -p "$gen" "$guest_obj/common" "$guest_obj/gles1" "$guest_obj/gles2" \
    "$guest_obj/control" "$guest_obj/system" "$guest_lib" \
    "$host_obj/common" "$host_obj/gles1" "$host_obj/gles2" "$host_obj/control" "$host_lib"

# emugen is part of the pinned AOSP source. It generates the client and server code
# from exactly the same .attrib/.in/.types protocol specifications.
c++ -std=c++11 -O2 -Wall -Wextra -I"$emugen_src" \
    "$emugen_src/ApiGen.cpp" \
    "$emugen_src/EntryPoint.cpp" \
    "$emugen_src/main.cpp" \
    "$emugen_src/strUtils.cpp" \
    "$emugen_src/TypeFactory.cpp" \
    -o "$out/emugen"

generate_pair() {
    name="$1"
    spec="$2"
    mkdir -p "$gen/guest/$name" "$gen/host/$name"
    "$out/emugen" -E "$gen/guest/$name" -i "$spec" "$name"
    "$out/emugen" -D "$gen/host/$name" -i "$spec" "$name"
    for file in \
        "$gen/guest/$name/${name}_entry.cpp" \
        "$gen/guest/$name/${name}_enc.cpp" \
        "$gen/guest/$name/${name}_client_context.cpp" \
        "$gen/host/$name/${name}_dec.cpp" \
        "$gen/host/$name/${name}_server_context.cpp"; do
        [ -s "$file" ] || { echo "emugen did not produce expected paired source: $file" >&2; exit 1; }
    done
    echo "Generated paired $name client/server protocol sources."
}
generate_pair gl "$guest_system/GLESv1_enc"
generate_pair gl2 "$guest_system/GLESv2_enc"
generate_pair renderControl "$guest_system/renderControl_enc"

guest_includes="-I$compat -I$common -I$host_include -I$guest_system/GLESv1_enc -I$guest_system/GLESv2_enc -I$guest_system/renderControl_enc -I$guest_system/OpenglSystemCommon -I$gen/guest/gl -I$gen/guest/gl2 -I$gen/guest/renderControl"
host_includes="-I$compat -I$common -I$host_include -I$osutils -I$host_libs/GLESv1_dec -I$host_libs/GLESv2_dec -I$host_libs/renderControl_dec -I$guest_system/GLESv1_enc -I$guest_system/GLESv2_enc -I$guest_system/renderControl_enc -I$gen/host/gl -I$gen/host/gl2 -I$gen/host/renderControl"

compile_guest() {
    output="$1"
    input="$2"
    includes="$3"
    # Intentional word splitting: includes contains only paths generated above.
    # shellcheck disable=SC2086
    "$guest_cxx" -std=c++11 -O2 -fPIC -DHAVE_ANDROID_OS=0 \
        -include "$compat/cutils/log.h" -Wno-unused-parameter -Wno-unused-function $includes -c "$input" -o "$output"
}
compile_host() {
    output="$1"
    input="$2"
    includes="$3"
    # shellcheck disable=SC2086
    "$host_cxx" -std=c++11 -O2 -fPIC -DHAVE_ANDROID_OS=0 \
        -include "$compat/cutils/log.h" -Wno-unused-parameter -Wno-unused-function $includes -c "$input" -o "$output"
}

# Guest shared codec common library. The pinned GLSharedGroup code is patched from
# libutils containers to equivalent STL maps/lists/mutexes for NDK compatibility.
for file in GLClientState.cpp GLSharedGroup.cpp glUtils.cpp TcpStream.cpp TimeUtils.cpp; do
    name=${file%.cpp}
    compile_guest "$guest_obj/common/$name.o" "$common/$file" "$guest_includes"
done
"$ar" rcs "$out/libOpenglCodecCommon.a" "$guest_obj/common/"*.o

# GLES 1 client encoder.
for file in GLEncoder.cpp GLEncoderUtils.cpp; do
    name=${file%.cpp}
    compile_guest "$guest_obj/gles1/$name.o" "$guest_system/GLESv1_enc/$file" "$guest_includes"
done
for file in gl_entry.cpp gl_enc.cpp gl_client_context.cpp; do
    name=${file%.cpp}
    compile_guest "$guest_obj/gles1/$name.o" "$gen/guest/gl/$file" "$guest_includes"
done
"$guest_cxx" -shared -Wl,-z,max-page-size=16384 -Wl,-soname,libGLESv1_enc.so \
    -o "$guest_lib/libGLESv1_enc.so" "$guest_obj/gles1/"*.o "$out/libOpenglCodecCommon.a" -llog

# GLES 2 client encoder.
for file in GL2Encoder.cpp GL2EncoderUtils.cpp; do
    name=${file%.cpp}
    compile_guest "$guest_obj/gles2/$name.o" "$guest_system/GLESv2_enc/$file" "$guest_includes"
done
for file in gl2_entry.cpp gl2_enc.cpp gl2_client_context.cpp; do
    name=${file%.cpp}
    compile_guest "$guest_obj/gles2/$name.o" "$gen/guest/gl2/$file" "$guest_includes"
done
"$guest_cxx" -shared -Wl,-z,max-page-size=16384 -Wl,-soname,libGLESv2_enc.so \
    -o "$guest_lib/libGLESv2_enc.so" "$guest_obj/gles2/"*.o "$out/libOpenglCodecCommon.a" -llog

# EGL render-control client encoder.
for file in renderControl_entry.cpp renderControl_enc.cpp renderControl_client_context.cpp; do
    name=${file%.cpp}
    compile_guest "$guest_obj/control/$name.o" "$gen/guest/renderControl/$file" "$guest_includes"
done
"$guest_cxx" -shared -Wl,-z,max-page-size=16384 -Wl,-soname,lib_renderControl_enc.so \
    -o "$guest_lib/lib_renderControl_enc.so" "$guest_obj/control/"*.o "$out/libOpenglCodecCommon.a" -llog

# The common guest connection library is built against the three matching encoders.
for file in HostConnection.cpp ThreadInfo.cpp; do
    name=${file%.cpp}
    compile_guest "$guest_obj/system/$name.o" "$guest_system/OpenglSystemCommon/$file" "$guest_includes"
done
"$guest_cxx" -shared -Wl,-z,max-page-size=16384 -Wl,-soname,libOpenglSystemCommon.so \
    -o "$guest_lib/libOpenglSystemCommon.so" "$guest_obj/system/"*.o "$out/libOpenglCodecCommon.a" \
    -L"$guest_lib" -lGLESv1_enc -lGLESv2_enc -l_renderControl_enc -llog

# Host decoder libraries are compiled from the paired generated server side. These static
# archives are the decoder half; the Android EGL/ANativeWindow RenderServer adapter is next.
for file in GLClientState.cpp GLSharedGroup.cpp glUtils.cpp TcpStream.cpp TimeUtils.cpp; do
    name=${file%.cpp}
    compile_host "$host_obj/common/$name.o" "$common/$file" "$host_includes"
done
"$ar" rcs "$host_lib/libOpenglCodecCommonHost.a" "$host_obj/common/"*.o

compile_host "$host_obj/gles1/GLDecoder.o" "$host_libs/GLESv1_dec/GLDecoder.cpp" "$host_includes"
compile_host "$host_obj/gles1/gl_dec.o" "$gen/host/gl/gl_dec.cpp" "$host_includes"
compile_host "$host_obj/gles1/gl_server_context.o" "$gen/host/gl/gl_server_context.cpp" "$host_includes"
"$ar" rcs "$host_lib/libGLESv1_dec.a" "$host_obj/gles1/"*.o

compile_host "$host_obj/gles2/GL2Decoder.o" "$host_libs/GLESv2_dec/GL2Decoder.cpp" "$host_includes"
compile_host "$host_obj/gles2/gl2_dec.o" "$gen/host/gl2/gl2_dec.cpp" "$host_includes"
compile_host "$host_obj/gles2/gl2_server_context.o" "$gen/host/gl2/gl2_server_context.cpp" "$host_includes"
"$ar" rcs "$host_lib/libGLESv2_dec.a" "$host_obj/gles2/"*.o

compile_host "$host_obj/control/renderControl_dec.o" "$gen/host/renderControl/renderControl_dec.cpp" "$host_includes"
compile_host "$host_obj/control/renderControl_server_context.o" "$gen/host/renderControl/renderControl_server_context.cpp" "$host_includes"
"$ar" rcs "$host_lib/lib_renderControl_dec.a" "$host_obj/control/"*.o

for library in \
    "$guest_lib/libGLESv1_enc.so" \
    "$guest_lib/libGLESv2_enc.so" \
    "$guest_lib/lib_renderControl_enc.so" \
    "$guest_lib/libOpenglSystemCommon.so"; do
    header=$("$readelf" -h "$library")
    echo "$header" | grep -q "Class:.*ELF64"
    echo "$header" | grep -q "Machine:.*AArch64"
    echo "Built arm64 guest library: $(basename "$library")"
done

for library in \
    "$host_lib/libGLESv1_dec.a" \
    "$host_lib/libGLESv2_dec.a" \
    "$host_lib/lib_renderControl_dec.a"; do
    "$ar" t "$library" >/dev/null
    echo "Built arm64 host decoder archive: $(basename "$library")"
done

runtime="$ndk/toolchains/llvm/prebuilt/$host/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so"
[ -s "$runtime" ] || { echo "NDK shared C++ runtime missing: $runtime" >&2; exit 1; }
cp "$runtime" "$guest_lib/libc++_shared.so"
header=$("$readelf" -h "$guest_lib/libc++_shared.so")
echo "$header" | grep -q "Class:.*ELF64"
echo "$header" | grep -q "Machine:.*AArch64"
echo "Packaged ARM64 NDK C++ runtime for the Android 7 guest libraries."
echo "Matched Goldfish GLES 1, GLES 2 and render-control codecs built from AOSP $revision."
echo "The Android ANativeWindow host server is not built by this step; guest software rendering remains active."
