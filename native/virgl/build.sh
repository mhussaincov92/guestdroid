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
virgl_src="$cache/virglrenderer-virglrenderer-1.3.0"
epoxy_src="$cache/libepoxy-1.5.10"
bdir="$out/build"
mkdir -p "$cache" "$out" "$prefix"
for tool in "$cc" "$ar" "$strip" meson ninja pkg-config curl patch sha256sum; do
    command -v "$tool" >/dev/null 2>&1 || { echo "Required VirGL build tool missing: $tool" >&2; exit 1; }
done
[ -d "$ndk" ] || { echo "Android NDK not found: $ndk" >&2; exit 1; }

fetch_tarball() {
    url="$1"; expected="$2"; directory="$3"
    archive="$cache/$(basename "$url" | sed 's/[?#].*$//')"
    if [ ! -d "$directory" ]; then
        curl --fail --location --retry 3 "$url" --output "$archive"
        printf '%s  %s\n' "$expected" "$archive" | sha256sum --check -
        tar -xzf "$archive" -C "$cache"
    fi
    [ -d "$directory" ] || { echo "Archive did not create expected directory: $directory" >&2; exit 1; }
}

fetch_tarball \
    "https://gitlab.freedesktop.org/virgl/virglrenderer/-/archive/virglrenderer-1.3.0/virglrenderer-virglrenderer-1.3.0.tar.gz" \
    "56170f8caa1bb642a2624b649e3bcca095ec2834814e5c308efc8a85a709e4ce" "$virgl_src"
fetch_tarball \
    "https://github.com/anholt/libepoxy/archive/refs/tags/1.5.10.tar.gz" \
    "a7ced37f4102b745ac86d6a70a9da399cc139ff168ba6b8002b4d8d43c900c15" "$epoxy_src"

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
