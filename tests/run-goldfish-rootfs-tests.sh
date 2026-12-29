#!/bin/sh
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
helper="$root/tools/configure-goldfish-rootfs.sh"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT INT TERM

libs="libOpenglSystemCommon.so libGLESv1_enc.so libGLESv2_enc.so lib_renderControl_enc.so libc++_shared.so"

make_guest_libs() {
    dir="$1"
    mkdir -p "$dir"
    for file in $libs; do
        printf 'guest-%s\n' "$file" > "$dir/$file"
    done
}

# API 24: install, re-run idempotently, then restore original and originally absent files.
r24="$tmp/api24"
mkdir -p "$r24/system/lib64" "$r24/.gd"
printf 'ro.build.version.sdk=24\n' > "$r24/system/build.prop"
for file in libOpenglSystemCommon.so libGLESv1_enc.so libGLESv2_enc.so libc++_shared.so; do
    printf 'original-%s\n' "$file" > "$r24/system/lib64/$file"
done
make_guest_libs "$r24/.gd/lib"

result=$(sh "$helper" "$r24" "$r24/.gd/lib" 1)
[ "$result" = "1" ]
[ -f "$r24/.gd/goldfish-active" ]
for file in $libs; do
    cmp -s "$r24/.gd/lib/$file" "$r24/system/lib64/$file"
done

# A second enable must not replace the first original backup with the new client library.
sh "$helper" "$r24" "$r24/.gd/lib" 1 >/dev/null
for file in libOpenglSystemCommon.so libGLESv1_enc.so libGLESv2_enc.so libc++_shared.so; do
    [ "$(cat "$r24/.gd/orig/system/lib64/$file")" = "original-$file" ]
done

result=$(sh "$helper" "$r24" "$r24/.gd/lib" 0)
[ "$result" = "0" ]
[ ! -e "$r24/.gd/goldfish-active" ]
for file in libOpenglSystemCommon.so libGLESv1_enc.so libGLESv2_enc.so libc++_shared.so; do
    [ "$(cat "$r24/system/lib64/$file")" = "original-$file" ]
done
[ ! -e "$r24/system/lib64/lib_renderControl_enc.so" ]

# API 25: enable, then remove one package library; the next attempt must restore all originals.
r25="$tmp/api25"
mkdir -p "$r25/system/lib64" "$r25/.gd"
printf 'ro.build.version.sdk=25\n' > "$r25/system/build.prop"
for file in $libs; do
    printf 'api25-original-%s\n' "$file" > "$r25/system/lib64/$file"
done
make_guest_libs "$r25/.gd/lib"
[ "$(sh "$helper" "$r25" "$r25/.gd/lib" 1)" = "1" ]
rm "$r25/.gd/lib/libGLESv2_enc.so"
[ "$(sh "$helper" "$r25" "$r25/.gd/lib" 1)" = "0" ]
[ ! -e "$r25/.gd/goldfish-active" ]
for file in $libs; do
    [ "$(cat "$r25/system/lib64/$file")" = "api25-original-$file" ]
done

# Unsupported Android 10 and incomplete packages must never change system libraries.
r29="$tmp/api29"
mkdir -p "$r29/system/lib64" "$r29/.gd"
printf 'ro.build.version.sdk=29\n' > "$r29/system/build.prop"
printf 'api29-original\n' > "$r29/system/lib64/libEGL_emulation.so"
make_guest_libs "$r29/.gd/lib"
[ "$(sh "$helper" "$r29" "$r29/.gd/lib" 1)" = "0" ]
[ "$(cat "$r29/system/lib64/libEGL_emulation.so")" = "api29-original" ]
[ ! -e "$r29/.gd/goldfish-active" ]

echo "Goldfish rootfs: API 24/25 install, idempotence, rollback and unsupported-version tests passed"
