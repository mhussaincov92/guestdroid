#!/bin/sh
# Fetch and patch the matched AOSP Goldfish guest/host pair, then verify the transport.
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
git -C "$source" apply --check \
    "$root/native/goldfish/patches/0001-guest-loopback-client.patch" \
    "$root/native/goldfish/patches/0002-host-loopback-listener.patch"
git -C "$source" apply \
    "$root/native/goldfish/patches/0001-guest-loopback-client.patch" \
    "$root/native/goldfish/patches/0002-host-loopback-listener.patch"

python3 "$root/native/goldfish/check_source.py" "$source"

cxx=${CXX:-c++}
"$cxx" -std=c++17 -O2 -Wall -Wextra -Werror \
    "$root/native/goldfish/transport_smoke.cpp" -pthread \
    -o "$build/transport-smoke"
"$build/transport-smoke"

echo "Matched Goldfish transport sources prepared at: $source"
echo "The full Android host GLES decoder is a separate build stage; no GPU acceleration is enabled by this transport build."
