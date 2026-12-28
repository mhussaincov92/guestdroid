package io.github.aaron_gh.guestdroid;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Small host-JVM regression tests for the archive format; no Android SDK or JUnit required. */
public final class GuestDataBackupTest {
    private static final String IMAGE_SHA1 = "0123456789abcdef0123456789abcdef01234567";

    private static final GuestDataBackup.FileMode MODES = new GuestDataBackup.FileMode() {
        @Override public int readMode(File file) { return Files.isSymbolicLink(file.toPath()) ? 0777 : file.isDirectory() ? 0755 : 0644; }
        @Override public String readLink(File file) throws IOException { return Files.readSymbolicLink(file.toPath()).toString(); }
        @Override public void writeMode(File file, int mode) {
            file.setReadable((mode & 0444) != 0, false);
            file.setWritable((mode & 0222) != 0, false);
            file.setExecutable((mode & 0111) != 0, false);
        }
        @Override public void createLink(String target, File file) throws IOException {
            Files.createSymbolicLink(file.toPath(), java.nio.file.Paths.get(target));
        }
    };

    private GuestDataBackupTest() { }

    public static void main(String[] args) throws Exception {
        roundTripRestoresFilesAndEmptyDirectories();
        mismatchedImageIsRejectedWithoutChangingExistingData();
        mismatchedImageChecksumIsRejectedWithoutChangingExistingData();
        unsafeZipPathIsRejectedWithoutWritingOutsideStaging();
        guestSessionAndDataOperationCannotOverlap();
        interruptedRestoreRecoversOriginalData();
        System.out.println("GuestDataBackup: 6 tests passed");
    }

    private static void roundTripRestoresFilesAndEmptyDirectories() throws Exception {
        File temp = Files.createTempDirectory("guestdroid-backup-roundtrip").toFile();
        try {
            File version = versionDirectory(temp);
            File data = new File(version, "rootfs/data");
            write(new File(data, "system/users/0.xml"), "guest settings");
            write(new File(data, "media/Download/hello.txt"), "hello guest");
            new File(data, "media/empty-folder").mkdirs();
            new File(data, "user/0").mkdirs();
            Files.createSymbolicLink(new File(data, "data").toPath(), java.nio.file.Paths.get("user/0"));

            ByteArrayOutputStream archive = new ByteArrayOutputStream();
            GuestDataBackup.Summary created = GuestDataBackup.createBackup(
                    data, "android-31-default", "31", IMAGE_SHA1, archive, MODES, null);
            check(created.entries >= 5, "backup did not include the complete data tree");
            check(created.bytes > 0, "backup reports no file data");

            write(new File(data, "system/users/0.xml"), "this must be replaced");
            GuestDataBackup.Summary restored = GuestDataBackup.restoreBackup(
                    new ByteArrayInputStream(archive.toByteArray()), version,
                    "android-31-default", "31", IMAGE_SHA1, MODES, null);
            check(restored.entries == created.entries, "restore entry count differs");
            check("guest settings".equals(read(new File(data, "system/users/0.xml"))),
                    "restore did not recover original file contents");
            check("hello guest".equals(read(new File(data, "media/Download/hello.txt"))),
                    "restore did not recover shared storage");
            check(new File(data, "media/empty-folder").isDirectory(),
                    "restore did not recover an empty directory");
            check(Files.isSymbolicLink(new File(data, "data").toPath()),
                    "restore did not recreate the data compatibility symlink");
            check("user/0".equals(Files.readSymbolicLink(new File(data, "data").toPath()).toString()),
                    "restore changed the symbolic link target");
        } finally {
            delete(temp);
        }
    }

    private static void mismatchedImageIsRejectedWithoutChangingExistingData() throws Exception {
        File temp = Files.createTempDirectory("guestdroid-backup-mismatch").toFile();
        try {
            File version = versionDirectory(temp);
            File data = new File(version, "rootfs/data");
            write(new File(data, "marker.txt"), "keep this data");
            ByteArrayOutputStream archive = new ByteArrayOutputStream();
            GuestDataBackup.createBackup(data, "android-31-default", "31", IMAGE_SHA1, archive, MODES, null);

            boolean rejected = false;
            try {
                GuestDataBackup.restoreBackup(new ByteArrayInputStream(archive.toByteArray()),
                        version, "android-34-default", "34", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", MODES, null);
            } catch (IOException expected) {
                rejected = true;
            }
            check(rejected, "backup for a different Android image was accepted");
            check("keep this data".equals(read(new File(data, "marker.txt"))),
                    "failed restore changed existing guest data");
        } finally {
            delete(temp);
        }
    }

    private static void mismatchedImageChecksumIsRejectedWithoutChangingExistingData() throws Exception {
        File temp = Files.createTempDirectory("guestdroid-backup-image-checksum").toFile();
        try {
            File version = versionDirectory(temp);
            File data = new File(version, "rootfs/data");
            write(new File(data, "marker.txt"), "keep this data");
            ByteArrayOutputStream archive = new ByteArrayOutputStream();
            GuestDataBackup.createBackup(data, "android-31-default", "31",
                    IMAGE_SHA1, archive, MODES, null);

            boolean rejected = false;
            try {
                GuestDataBackup.restoreBackup(new ByteArrayInputStream(archive.toByteArray()),
                        version, "android-31-default", "31",
                        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", MODES, null);
            } catch (IOException expected) {
                rejected = true;
            }
            check(rejected, "backup for a different revision of the same Android version was accepted");
            check("keep this data".equals(read(new File(data, "marker.txt"))),
                    "failed checksum-mismatch restore changed existing guest data");
        } finally {
            delete(temp);
        }
    }

    private static void unsafeZipPathIsRejectedWithoutWritingOutsideStaging() throws Exception {
        File temp = Files.createTempDirectory("guestdroid-backup-traversal").toFile();
        try {
            File version = versionDirectory(temp);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry("data/../../escape.txt"));
                zip.write("no".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            boolean rejected = false;
            try {
                GuestDataBackup.restoreBackup(new ByteArrayInputStream(bytes.toByteArray()),
                        version, "android-31-default", "31", IMAGE_SHA1, MODES, null);
            } catch (IOException expected) {
                rejected = true;
            }
            check(rejected, "path traversal entry was accepted");
            check(!new File(version, "escape.txt").exists(),
                    "unsafe archive wrote outside the restore staging directory");
        } finally {
            delete(temp);
        }
    }

    private static void guestSessionAndDataOperationCannotOverlap() throws Exception {
        File temp = Files.createTempDirectory("guestdroid-backup-lock").toFile();
        try {
            File data = new File(temp, "data");
            write(new File(data, "marker.txt"), "guest data");
            check(GuestDataBackup.beginGuestSession(), "guest session lock was not acquired");
            boolean rejected = false;
            try {
                GuestDataBackup.createBackup(data, "android-31-default", "31", IMAGE_SHA1,
                        new ByteArrayOutputStream(), MODES, null);
            } catch (IOException expected) {
                rejected = true;
            } finally {
                GuestDataBackup.endGuestSession();
            }
            check(rejected, "backup was allowed while the guest session was active");
            GuestDataBackup.createBackup(data, "android-31-default", "31", IMAGE_SHA1,
                    new ByteArrayOutputStream(), MODES, null);

            GuestDataBackup.beginOperation();
            try {
                check(!GuestDataBackup.beginGuestSession(),
                        "guest startup was allowed while a backup operation was active");
            } finally {
                GuestDataBackup.endOperation();
            }
        } finally {
            delete(temp);
        }
    }

    private static void interruptedRestoreRecoversOriginalData() throws Exception {
        File temp = Files.createTempDirectory("guestdroid-backup-recovery").toFile();
        try {
            File version = versionDirectory(temp);
            File rootfs = new File(version, "rootfs");
            File previous = new File(rootfs, "data.guestdroid-previous");
            write(new File(previous, "marker.txt"), "original guest data");
            File staged = new File(version, ".guestdroid-restore/data");
            write(new File(staged, "marker.txt"), "uncommitted replacement");
            new File(version, ".guestdroid-restore-in-progress").createNewFile();

            GuestDataBackup.recoverInterruptedRestore(version);
            check("original guest data".equals(read(new File(rootfs, "data/marker.txt"))),
                    "interrupted restore did not roll back to original data");
            check(!new File(version, ".guestdroid-restore-in-progress").exists(),
                    "recovery marker was not cleared");
            check(!new File(rootfs, "data.guestdroid-previous").exists(),
                    "previous-data recovery copy was not removed");
        } finally {
            delete(temp);
        }
    }

    private static File versionDirectory(File temp) throws IOException {
        File version = new File(temp, "android-31-default");
        File rootfs = new File(version, "rootfs");
        if (!rootfs.mkdirs()) throw new IOException("cannot create test rootfs");
        return version;
    }

    private static void write(File file, String text) throws IOException {
        File parent = file.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("cannot create test directory");
        Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void delete(File file) throws IOException {
        if (!file.exists() && !Files.isSymbolicLink(file.toPath())) return;
        if (Files.isSymbolicLink(file.toPath())) {
            Files.delete(file.toPath());
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) delete(child);
        }
        if (!file.delete()) throw new IOException("cannot clean test path " + file);
    }
}
