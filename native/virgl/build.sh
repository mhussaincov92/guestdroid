#!/bin/sh
# Build the Android-side VirGL vtest renderer using the Android NDK.
set -eu
root=$(cd "$(dirname "$0")/../.." && pwd)
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}
ndk=${ANDROID_NDK:-$sdk/ndk/27.3.13750724}
host=linux-x86_64
case "$(uname -s)-$(uname -m)" in
    Linux-x86_64|Linux-aarch64|Linux-arm64) host=linux-x86_64 ;;
    Darwin-x86_64) host=darwin-x86_64 ;;
    Darwin-arm64|Darwin-aarch64) host=darwin-arm64 ;;
    *) echo "Unsupported NDK host: $(uname -s)-$(uname -m)" >&2; exit 1 ;;
esac
tc="$ndk/toolchains/llvm/prebuilt/$host/bin"
cc="$tc/aarch64-linux-android31-clang"
ar="$tc/llvm-ar"
strip="$tc/llvm-strip"
cache="$root/build/virgl-src"
out="$root/build/virgl"
prefix="$out/prefix"
virgl_src="$cache/virglrenderer-1.3.0-source"
epoxy_src="$cache/libepoxy-1.5.10-source"
bdir="$out/build"
virgl_commit="ca50e008863837e094747a69974dde3ae148aeaa"
epoxy_commit="c84bc9459357a40e46e2fec0408d04fbdde2c973"
mkdir -p "$cache" "$out" "$prefix"
for tool in "$cc" "$ar" "$strip" git meson ninja pkg-config patch; do
    command -v "$tool" >/dev/null 2>&1 || { echo "Required VirGL build tool missing: $tool" >&2; exit 1; }
done
[ -d "$ndk" ] || { echo "Android NDK not found: $ndk" >&2; exit 1; }

fetch_git_checkout() {
    url="$1"; revision="$2"; directory="$3"
    mkdir -p "$directory"
    if [ ! -d "$directory/.git" ]; then
        git -C "$directory" init -q
        git -C "$directory" remote add origin "$url"
    fi
    git -C "$directory" fetch --quiet --depth=1 origin "$revision"
    git -C "$directory" checkout --quiet --detach FETCH_HEAD
    actual=$(git -C "$directory" rev-parse HEAD)
    [ "$actual" = "$revision" ] || {
        echo "Source revision mismatch for $directory: expected $revision, got $actual" >&2
        exit 1
    }
}

fetch_git_checkout "https://gitlab.freedesktop.org/virgl/virglrenderer.git" "$virgl_commit" "$virgl_src"
fetch_git_checkout "https://github.com/anholt/libepoxy.git" "$epoxy_commit" "$epoxy_src"

if [ ! -f "$virgl_src/.guestdroid-android-patched" ]; then
    patch -s -d "$virgl_src" -p1 < "$root/native/virgl/patches/0001-android-egl.patch"
    patch -s -d "$virgl_src" -p1 < "$root/native/virgl/patches/0002-android-ashmem.patch"
    patch -s -d "$virgl_src" -p1 < "$root/native/virgl/patches/0003-mesa-os-detection.patch"
    touch "$virgl_src/.guestdroid-android-patched"
fi

cross="$out/android-arm64.ini"
cat > "$cross" <<CROSS
[binaries]
c = '$cc'
ar = '$ar'
strip = '$strip'
pkgconfig = '$prefix/pkg-config'

[built-in options]
c_args = ['-O2', '-fPIC']
c_link_args = ['-Wl,-z,max-page-size=16384']
default_library = 'static'

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'aarch64'
endian = 'little'
CROSS
cat > "$prefix/pkg-config" <<PKG
#!/bin/sh
PKG_CONFIG_DIR= PKG_CONFIG_LIBDIR='$prefix/lib/pkgconfig' exec pkg-config --static "\$@"
PKG
chmod 755 "$prefix/pkg-config"

meson_setup() {
    directory="$1"; source="$2"; shift 2
    if [ -d "$directory/meson-private" ]; then
        meson setup --reconfigure "$directory" "$source" "$@"
    else
        meson setup "$directory" "$source" "$@"
    fi
}
meson_setup "$bdir/epoxy" "$epoxy_src" \
    --cross-file "$cross" --prefix "$prefix" --libdir lib \
    -Degl=yes -Dglx=no -Dx11=false -Dtests=false --buildtype=release
ninja -C "$bdir/epoxy" install
meson_setup "$bdir/virgl" "$virgl_src" \
    --cross-file "$cross" --prefix "$prefix" --libdir lib \
    -Dplatforms=egl -Dvenus=false -Dtests=false -Dvideo=false --buildtype=release
ninja -C "$bdir/virgl" vtest/virgl_test_server
server="$bdir/virgl/vtest/virgl_test_server"
[ -s "$server" ] || { echo "VirGL server executable was not produced." >&2; exit 1; }
"$strip" -o "$out/libvirgl-server.so" "$server"
chmod 755 "$out/libvirgl-server.so"
"$tc/llvm-readelf" -h "$out/libvirgl-server.so" | grep -E 'Class:|Machine:'
echo "Built host VirGL server: $out/libvirgl-server.so"
