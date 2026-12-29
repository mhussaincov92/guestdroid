#!/bin/sh
# Install/restore the pinned Goldfish client libraries for one Android 7 guest image.
# Usage: configure-goldfish-rootfs.sh ROOTFS GUEST_LIB_DIR ENABLE
set -eu

R=${1:?rootfs path required}
GUEST_LIB=${2:?guest library directory required}
REQUESTED=${3:-0}
API=$(sed -n 's/^ro.build.version.sdk=//p' "$R/system/build.prop" 2>/dev/null)
API=${API:-25}
SYSTEM_LIB="$R/system/lib64"
BACKUP="$R/.gd/orig/system/lib64"
STAGE="$SYSTEM_LIB/.gd-goldfish-stage.$$"
ACTIVE="$R/.gd/goldfish-active"
LIBS="libOpenglSystemCommon.so libGLESv1_enc.so libGLESv2_enc.so lib_renderControl_enc.so libc++_shared.so"

restore_originals() {
    mkdir -p "$SYSTEM_LIB"
    for file in $LIBS; do
        if [ -f "$BACKUP/$file" ]; then
            cp "$BACKUP/$file" "$SYSTEM_LIB/$file"
        elif [ -f "$BACKUP/$file.created" ]; then
            rm -f "$SYSTEM_LIB/$file"
        fi
    done
    rm -f "$ACTIVE"
}

if [ "$REQUESTED" = "1" ] && { [ "$API" -eq 24 ] || [ "$API" -eq 25 ]; }         && [ -d "$SYSTEM_LIB" ]; then
    READY=1
    for file in $LIBS; do
        if [ ! -s "$GUEST_LIB/$file" ]; then READY=0; fi
    done

    if [ "$READY" = "1" ]; then
        rm -rf "$STAGE"
        mkdir -p "$STAGE" "$BACKUP"

        # Stage and verify every incoming file before modifying the guest system.
        for file in $LIBS; do
            cp "$GUEST_LIB/$file" "$STAGE/$file"
            chmod 0644 "$STAGE/$file"
            if ! cmp -s "$GUEST_LIB/$file" "$STAGE/$file"; then
                echo "Goldfish staging verification failed for $file." >&2
                rm -rf "$STAGE"
                exit 1
            fi
        done

        # Preserve the first original image files; never back up an earlier experimental copy.
        for file in $LIBS; do
            if [ -f "$SYSTEM_LIB/$file" ] && [ ! -e "$BACKUP/$file" ]                     && [ ! -e "$BACKUP/$file.created" ]; then
                cp "$SYSTEM_LIB/$file" "$BACKUP/$file"
            elif [ ! -f "$SYSTEM_LIB/$file" ] && [ ! -e "$BACKUP/$file" ]                     && [ ! -e "$BACKUP/$file.created" ]; then
                : > "$BACKUP/$file.created"
            fi
        done

        for file in $LIBS; do
            mv -f "$STAGE/$file" "$SYSTEM_LIB/$file"
        done
        rm -rf "$STAGE"
        : > "$ACTIVE"
        echo "Goldfish client libraries installed for Android API $API." >&2
        printf '1\n'
        exit 0
    fi

    echo "Goldfish disabled: the packaged guest libraries are incomplete." >&2
elif [ "$REQUESTED" = "1" ]; then
    echo "Goldfish disabled: only Android 7.0/7.1 arm64 guest images are supported." >&2
fi

rm -rf "$STAGE"
restore_originals
printf '0\n'
