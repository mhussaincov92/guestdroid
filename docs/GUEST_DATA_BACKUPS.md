# GuestDroid guest-data backups

GuestDroid backups contain the guest's writable `/data` tree. They do not contain the Android system image (`/system`, `/vendor`, `/product`, or the other read-only image partitions).

## Create a backup

1. Stop the guest.
2. Open **Android Versions**.
3. Choose the installed Android image.
4. Choose **Back Up Guest Data**.
5. Choose a destination in the Android file picker.

The ZIP archive contains a format manifest, each file's byte count and SHA-256 digest, directory entries, symbolic-link targets, basic Unix permission bits and modification times. Symbolic links are recorded as links, not followed. Unsupported special file types cause the backup to stop rather than silently omit them.

## Restore a backup

1. Make sure the exact Android image used to create the backup is still installed.
2. Stop the guest.
3. Open **Android Versions**, choose that installed image and choose **Restore Guest Data**.
4. Select the backup and read the replacement warning.
5. Confirm the restore.

GuestDroid checks the archive format, image ID, API level, the installed system-image archive checksum, paths, entry count, total size and per-file SHA-256 digests. Matching only the Android marketing version is not sufficient: a different system-image revision is rejected. It extracts to a private staging directory first. Only after validation does it swap the staged `data` directory into place. A recovery marker lets the next guest start roll back or finish cleanup if the app is interrupted during that final swap.

The running guest and backup/restore operations are mutually exclusive. Restore rejects a backup from another image, even if the Android API level is the same.

## Scope and limitations

This first format is data-only: the Android system image must be reinstalled separately. It preserves file contents, directory structure, symbolic-link targets, basic read/write/execute permission bits and modification times. It does not preserve numeric owner/group IDs, extended attributes, hard-link relationships or SELinux labels. It is not yet a substitute for a second independent copy of important files.

The archive engine has host-JVM regression tests for round-trip restore, symbolic links, wrong-image rejection, unsafe paths, guest-session exclusion and interrupted-restore recovery. Device-level validation is still required on real Android guest images before treating restores as production-safe.
