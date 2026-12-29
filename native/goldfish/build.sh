#!/bin/sh
# Fetch and patch the matched AOSP Goldfish pair, build its codecs, then test its real TcpStream.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
build="$root/build/goldfish"
source="$build/platform-development"
revision=5cba0d859ea71756ff944e21816ecfe7083fb9bb
mkdir -p "$build"

if [ ! -d "$source/.git" ]; then
    mkdir -p "$source"
    git -C "$source" init -q
    git -C "$source" remote add origin https://android.googlesource.com/platform/development
fi

git -C "$source" fetch --quiet --filter=blob:none --depth=1 origin "$revision"
actual=$(git -C "$source" rev-parse FETCH_HEAD)
[ "$actual" = "$revision" ] || {
    echo "AOSP source revision mismatch: expected $revision, got $actual" >&2
    exit 1
}

git -C "$source" sparse-checkout init --cone
git -C "$source" sparse-checkout set tools/emulator/opengl
git -C "$source" checkout --quiet --detach "$revision"

git -C "$source" reset --hard "$revision"
git -C "$source" clean -fd
python3 "$root/native/goldfish/patch_source.py" "$source"
python3 "$root/native/goldfish/check_source.py" "$source"

opengl="$source/tools/emulator/opengl"
cxx=${CXX:-c++}
"$cxx" -std=c++17 -O2 -Wall -Wextra -Wno-unused-parameter \
    -I"$opengl/shared/OpenglCodecCommon" \
    -I"$opengl/host/include/libOpenglRender" \
    "$root/native/goldfish/transport_smoke.cpp" \
    "$opengl/shared/OpenglCodecCommon/TcpStream.cpp" \
    -pthread -o "$build/transport-smoke"
"$build/transport-smoke"

# Build the paired guest encoders and host decoders from the same three AOSP protocol specs.
sh "$root/native/goldfish/build-codecs.sh"

echo "Matched Goldfish codecs and loopback transport built from AOSP $revision."
echo "The ANativeWindow RenderServer integration remains separate; guest software rendering stays active."
