package io.github.aaron_gh.guestdroid;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Creates and restores a data-only GuestDroid backup.
 *
 * The Android system image is deliberately excluded. A restore is tied to the exact installed
 * image ID and API level, is extracted to a staging directory, and is swapped into place only
 * after every entry and SHA-256 digest has been checked.
 */
final class GuestDataBackup {
    static final int FORMAT_VERSION = 2;
    private static final String MANIFEST = "META-INF/guestdroid-backup.properties";
    private static final int MAX_ENTRIES = 100000;
    private static final int MAX_MANIFEST_BYTES = 64 * 1024 * 1024;
    private static final long SPACE_RESERVE_BYTES = 8L * 1024 * 1024;
    private static final String STAGING_NAME = ".guestdroid-restore";
    private static final String JOURNAL_NAME = ".guestdroid-restore-in-progress";
    private static final String PREVIOUS_NAME = "data.guestdroid-previous";
    private static boolean operationInProgress;
    private static boolean guestSessionActive;

    static synchronized boolean isOperationInProgress() {
        return operationInProgress;
    }

    static synchronized boolean beginGuestSession() {
        if (operationInProgress || guestSessionActive) return false;
        guestSessionActive = true;
        return true;
    }

    static synchronized void endGuestSession() {
        guestSessionActive = false;
    }

    private static synchronized void beginOperation() throws IOException {
        if (operationInProgress || guestSessionActive) {
            throw new IOException("Stop the guest before backing up or restoring its data.");
        }
        operationInProgress = true;
    }

    private static synchronized void endOperation() {
        operationInProgress = false;
    }

    interface FileMode {
        int readMode(File file) throws IOException;
        String readLink(File file) throws IOException;
        void writeMode(File file, int mode) throws IOException;
        void createLink(String target, File file) throws IOException;
    }

    interface Progress {
        boolean isCancelled();
        void onProgress(String message, long completedBytes, int entries);
    }

    static final class Summary {
        final long bytes;
        final int entries;

        Summary(long bytes, int entries) {
            this.bytes = bytes;
            this.entries = entries;
        }
    }

    private static final class EntryRecord {
        final String path;
        final boolean directory;
        final boolean symlink;
        final long bytes;
        final String digest;
        final int mode;
        final long modified;
        final String linkTarget;

        EntryRecord(String path, boolean directory, boolean symlink, long bytes, String digest,
                int mode, long modified, String linkTarget) {
            this.path = path;
            this.directory = directory;
            this.symlink = symlink;
            this.bytes = bytes;
            this.digest = digest;
            this.mode = mode;
            this.modified = modified;
            this.linkTarget = linkTarget;
        }
    }

    private static final class ActualEntry {
        final String path;
        final boolean directory;
        final long bytes;
        final String digest;
        final long modified;

        ActualEntry(String path, boolean directory, long bytes, String digest, long modified) {
            this.path = path;
            this.directory = directory;
            this.bytes = bytes;
            this.digest = digest;
            this.modified = modified;
        }
    }

    private GuestDataBackup() {
    }

    static Summary createBackup(File dataDirectory, String versionId, String apiLevel, String imageSha1,
            OutputStream destination, FileMode fileMode, Progress progress) throws IOException {
        beginOperation();
        try {
            return createBackupInternal(dataDirectory, versionId, apiLevel, imageSha1, destination, fileMode, progress);
        } finally {
            endOperation();
        }
    }

    private static Summary createBackupInternal(File dataDirectory, String versionId, String apiLevel, String imageSha1,
            OutputStream destination, FileMode fileMode, Progress progress) throws IOException {
        requireIdentity(versionId, apiLevel, imageSha1);
        if (destination == null || fileMode == null) throw new IOException("Backup destination is unavailable.");
        File root = dataDirectory.getCanonicalFile();
        if (!root.isDirectory() || java.nio.file.Files.isSymbolicLink(dataDirectory.toPath())) {
            throw new IOException("The guest data directory is missing or is not a normal directory.");
        }

        List<EntryRecord> records = new ArrayList<>();
        long[] total = { 0L };
        try (ZipOutputStream zip = new ZipOutputStream(destination)) {
            zip.setLevel(Deflater.BEST_SPEED);
            writeNode(root, root, "data/", zip, records, total, fileMode, progress);
            checkCancelled(progress);
            Properties manifest = new Properties();
            manifest.setProperty("format", Integer.toString(FORMAT_VERSION));
            manifest.setProperty("version_id", versionId);
            manifest.setProperty("api_level", apiLevel);
            manifest.setProperty("image_sha1", imageSha1);
            manifest.setProperty("entry_count", Integer.toString(records.size()));
            manifest.setProperty("total_bytes", Long.toString(total[0]));
            for (int i = 0; i < records.size(); i++) {
                EntryRecord e = records.get(i);
                String prefix = "entry." + i + ".";
                manifest.setProperty(prefix + "path", Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(e.path.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                manifest.setProperty(prefix + "type", e.directory ? "directory" : e.symlink ? "symlink" : "file");
                manifest.setProperty(prefix + "bytes", Long.toString(e.bytes));
                manifest.setProperty(prefix + "mode", Integer.toString(e.mode));
                manifest.setProperty(prefix + "modified", Long.toString(e.modified));
                if (e.symlink) {
                    manifest.setProperty(prefix + "link_target", Base64.getUrlEncoder().withoutPadding()
                            .encodeToString(e.linkTarget.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                } else if (!e.directory) {
                    manifest.setProperty(prefix + "sha256", e.digest);
                }
            }
            zip.putNextEntry(new ZipEntry(MANIFEST));
            manifest.store(zip, "GuestDroid data-only backup");
            zip.closeEntry();
        }
        return new Summary(total[0], records.size());
    }

    private static void writeNode(File root, File node, String archivePath, ZipOutputStream zip,
            List<EntryRecord> records, long[] total, FileMode fileMode, Progress progress) throws IOException {
        checkCancelled(progress);
        if (records.size() >= MAX_ENTRIES) throw new IOException("The guest data contains too many files for this backup format.");
        if (java.nio.file.Files.isSymbolicLink(node.toPath())) {
            String target = fileMode.readLink(node);
            if (target == null || target.isEmpty() || target.length() > 4096 || target.indexOf('\0') >= 0) {
                throw new IOException("An invalid symbolic link was found in guest data: " + node.getName());
            }
            String name = archivePath.endsWith("/") ? archivePath.substring(0, archivePath.length() - 1) : archivePath;
            zip.putNextEntry(new ZipEntry(name));
            zip.closeEntry();
            records.add(new EntryRecord(name, false, true, 0, "", fileMode.readMode(node) & 0777,
                    node.lastModified(), target));
            if (progress != null) progress.onProgress("Backing up link " + node.getName(), total[0], records.size());
            return;
        }
        File canonical = node.getCanonicalFile();
        if (!canonical.toPath().startsWith(root.toPath())) throw new IOException("Guest data path escaped its directory.");
        boolean directory = node.isDirectory();
        if (!directory && !node.isFile()) throw new IOException("Unsupported file type in guest data: " + node.getName());

        int mode = fileMode.readMode(node) & 0777;
        long modified = node.lastModified();
        if (directory) {
            String name = archivePath.endsWith("/") ? archivePath : archivePath + "/";
            ZipEntry entry = new ZipEntry(name);
            if (modified > 0) entry.setTime(modified);
            zip.putNextEntry(entry);
            zip.closeEntry();
            records.add(new EntryRecord(name, true, false, 0, "", mode, modified, null));
            File[] children = node.listFiles();
            if (children == null) throw new IOException("Cannot read guest data directory: " + node.getName());
            java.util.Arrays.sort(children, (a, b) -> a.getName().compareTo(b.getName()));
            for (File child : children) {
                String childPath = name + child.getName();
                writeNode(root, child, childPath, zip, records, total, fileMode, progress);
            }
            return;
        }

        String name = archivePath.endsWith("/") ? archivePath.substring(0, archivePath.length() - 1) : archivePath;
        ZipEntry entry = new ZipEntry(name);
        if (modified > 0) entry.setTime(modified);
        zip.putNextEntry(entry);
        MessageDigest digest = sha256();
        long bytes = 0;
        try (InputStream in = new DigestInputStream(new FileInputStream(node), digest)) {
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) != -1) {
                checkCancelled(progress);
                zip.write(buffer, 0, n);
                bytes += n;
                total[0] += n;
                if (total[0] < 0) throw new IOException("Guest data size overflow.");
            }
        }
        zip.closeEntry();
        if (bytes != node.length() || modified != node.lastModified()) {
            throw new IOException("Guest data changed during backup: " + node.getName());
        }
        records.add(new EntryRecord(name, false, false, bytes, hex(digest.digest()), mode, modified, null));
        if (progress != null) progress.onProgress("Backing up " + node.getName(), total[0], records.size());
    }

    static Summary restoreBackup(InputStream source, File versionDirectory, String versionId, String apiLevel,
            String imageSha1, FileMode fileMode, Progress progress) throws IOException {
        beginOperation();
        try {
            return restoreBackupInternal(source, versionDirectory, versionId, apiLevel, imageSha1, fileMode, progress);
        } finally {
            endOperation();
        }
    }

    private static Summary restoreBackupInternal(InputStream source, File versionDirectory, String versionId,
            String apiLevel, String imageSha1, FileMode fileMode, Progress progress) throws IOException {
        requireIdentity(versionId, apiLevel, imageSha1);
        if (source == null || fileMode == null) throw new IOException("Backup file is unavailable.");
        recoverInterruptedRestore(versionDirectory);

        File version = versionDirectory.getCanonicalFile();
        File rootfs = new File(version, "rootfs").getCanonicalFile();
        if (!rootfs.isDirectory()) throw new IOException("The matching Android system image is not installed.");
        File staging = new File(version, STAGING_NAME);
        deleteTree(staging);
        if (!staging.mkdirs()) throw new IOException("Cannot create the restore staging directory.");
        File stagedData = new File(staging, "data");
        List<ActualEntry> actual = new ArrayList<>();
        Set<String> paths = new HashSet<>();
        Properties manifest = null;
        long total = 0;
        long freeAtStart = staging.getUsableSpace();
        long maxBytes = Math.max(0, freeAtStart - SPACE_RESERVE_BYTES);

        try (ZipInputStream zip = new ZipInputStream(source)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                checkCancelled(progress);
                String name = entry.getName();
                if (manifest != null) throw new IOException("The backup contains entries after its manifest.");
                if (MANIFEST.equals(name)) {
                    byte[] bytes = readLimited(zip, MAX_MANIFEST_BYTES);
                    manifest = new Properties();
                    manifest.load(new ByteArrayInputStream(bytes));
                    zip.closeEntry();
                    continue;
                }
                validateArchivePath(name, entry.isDirectory());
                if (!paths.add(name)) throw new IOException("The backup contains a duplicate path: " + name);
                if (actual.size() >= MAX_ENTRIES) throw new IOException("The backup contains too many entries.");
                File target = safeTarget(staging, name);
                boolean directory = entry.isDirectory();
                long modified = entry.getTime();
                if (directory) {
                    if (!target.isDirectory() && !target.mkdirs()) throw new IOException("Cannot create guest data directory.");
                    actual.add(new ActualEntry(name, true, 0, "", modified));
                } else {
                    File parent = target.getParentFile();
                    if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("Cannot create restore directory.");
                    MessageDigest digest = sha256();
                    long fileBytes = 0;
                    try (OutputStream out = new FileOutputStream(target)) {
                        byte[] buffer = new byte[64 * 1024];
                        int n;
                        while ((n = zip.read(buffer)) != -1) {
                            checkCancelled(progress);
                            fileBytes += n;
                            total += n;
                            if (fileBytes < 0 || total < 0 || total > maxBytes) {
                                throw new IOException("There is not enough free storage to restore this backup safely.");
                            }
                            digest.update(buffer, 0, n);
                            out.write(buffer, 0, n);
                        }
                    }
                    actual.add(new ActualEntry(name, false, fileBytes, hex(digest.digest()), modified));
                    if (progress != null) progress.onProgress("Restoring " + target.getName(), total, actual.size());
                }
                zip.closeEntry();
            }
            if (manifest == null) throw new IOException("This is not a GuestDroid backup: its manifest is missing.");
            List<EntryRecord> records = readAndValidateManifest(manifest, versionId, apiLevel, imageSha1, actual, total);
            applyMetadata(staging, records, fileMode);
            File oldData = new File(rootfs, PREVIOUS_NAME);
            File currentData = new File(rootfs, "data");
            if (java.nio.file.Files.isSymbolicLink(currentData.toPath())) {
                throw new IOException("The existing guest data path is a symbolic link; restore was stopped.");
            }
            if (oldData.exists()) throw new IOException("A previous restore needs recovery before another restore can start.");
            File journal = new File(version, JOURNAL_NAME);
            try (FileOutputStream out = new FileOutputStream(journal)) {
                out.write((versionId + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            if (currentData.exists() && !currentData.renameTo(oldData)) {
                journal.delete();
                throw new IOException("Cannot protect the existing guest data before restore.");
            }
            if (!stagedData.renameTo(currentData)) {
                if (oldData.exists()) oldData.renameTo(currentData);
                journal.delete();
                throw new IOException("Cannot put the restored guest data in place; the original data was kept.");
            }
            deleteTree(oldData);
            deleteTree(staging);
            if (!journal.delete() && journal.exists()) {
                throw new IOException("Restore succeeded, but its recovery marker could not be removed.");
            }
            return new Summary(total, actual.size());
        } catch (IOException | RuntimeException e) {
            // If the swap began, leave its journal for recoverInterruptedRestore rather than
            // deleting the only recoverable copy of the user's original data.
            File journal = new File(version, JOURNAL_NAME);
            if (!journal.exists()) deleteTree(staging);
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("The backup could not be restored safely.", e);
        }
    }

    private static List<EntryRecord> readAndValidateManifest(Properties p, String versionId, String apiLevel,
            String imageSha1, List<ActualEntry> actual, long total) throws IOException {
        if (!Integer.toString(FORMAT_VERSION).equals(p.getProperty("format"))) {
            throw new IOException("This backup format is not supported.");
        }
        if (!versionId.equals(p.getProperty("version_id")) || !apiLevel.equals(p.getProperty("api_level"))
                || !imageSha1.equalsIgnoreCase(p.getProperty("image_sha1"))) {
            throw new IOException("This backup belongs to a different Android image revision or version.");
        }
        int count = parseInt(p.getProperty("entry_count"), "entry count");
        long expectedTotal = parseLong(p.getProperty("total_bytes"), "total byte count");
        if (count < 1 || count > MAX_ENTRIES || count != actual.size() || expectedTotal != total) {
            throw new IOException("The backup's file list or size does not match its contents.");
        }
        Map<String, ActualEntry> actualByPath = new HashMap<>();
        for (ActualEntry entry : actual) actualByPath.put(entry.path, entry);
        List<EntryRecord> records = new ArrayList<>();
        Set<String> manifestPaths = new HashSet<>();
        for (int i = 0; i < count; i++) {
            String prefix = "entry." + i + ".";
            String encoded = p.getProperty(prefix + "path");
            if (encoded == null) throw new IOException("The backup manifest is incomplete.");
            String path;
            try {
                path = new String(Base64.getUrlDecoder().decode(encoded), java.nio.charset.StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                throw new IOException("The backup manifest contains an invalid path.", e);
            }
            String type = p.getProperty(prefix + "type");
            boolean directory = "directory".equals(type);
            boolean symlink = "symlink".equals(type);
            if (!directory && !symlink && !"file".equals(type)) throw new IOException("Invalid entry type in backup manifest.");
            validateArchivePath(path, directory);
            if (!manifestPaths.add(path)) throw new IOException("The backup manifest contains duplicate paths.");
            long bytes = parseLong(p.getProperty(prefix + "bytes"), "entry size");
            int mode = parseInt(p.getProperty(prefix + "mode"), "file mode");
            long modified = parseLong(p.getProperty(prefix + "modified"), "modified time");
            if (bytes < 0 || mode < 0 || (mode & ~0777) != 0) throw new IOException("Invalid file metadata in backup manifest.");
            String digest = directory || symlink ? "" : p.getProperty(prefix + "sha256", "");
            String linkTarget = null;
            if (!directory && !symlink && !digest.matches("[0-9a-f]{64}")) {
                throw new IOException("Invalid file digest in backup manifest.");
            }
            if (symlink) {
                String encodedTarget = p.getProperty(prefix + "link_target");
                if (encodedTarget == null) throw new IOException("A symbolic link target is missing from the backup manifest.");
                try {
                    linkTarget = new String(Base64.getUrlDecoder().decode(encodedTarget),
                            java.nio.charset.StandardCharsets.UTF_8);
                } catch (IllegalArgumentException e) {
                    throw new IOException("A symbolic link target in the backup manifest is invalid.", e);
                }
                if (linkTarget.isEmpty() || linkTarget.length() > 4096 || linkTarget.indexOf('\0') >= 0 || bytes != 0) {
                    throw new IOException("A symbolic link target in the backup manifest is invalid.");
                }
            }
            ActualEntry found = actualByPath.get(path);
            boolean contentMatches = found != null && (directory
                    ? found.directory && found.bytes == 0
                    : !found.directory && found.bytes == bytes
                            && (symlink ? found.digest.equals(hex(sha256().digest()))
                                    : found.digest.equals(digest)));
            if (!contentMatches) throw new IOException("A backup file failed its integrity check: " + path);
            records.add(new EntryRecord(path, directory, symlink, bytes, digest, mode, modified, linkTarget));
        }
        if (manifestPaths.size() != actual.size()) throw new IOException("The backup contains files not listed in its manifest.");
        if (!manifestPaths.contains("data/")) throw new IOException("The backup is missing its guest data root directory.");
        for (EntryRecord link : records) {
            if (!link.symlink) continue;
            for (EntryRecord other : records) {
                if (!other.path.equals(link.path) && other.path.startsWith(link.path + "/")) {
                    throw new IOException("The backup places a file below a symbolic link: " + link.path);
                }
            }
        }
        return records;
    }

    private static void applyMetadata(File staging, List<EntryRecord> records, FileMode fileMode) throws IOException {
        // Create links only after all ordinary paths have been extracted and validated. A link
        // can therefore never redirect a later archive write outside the private staging tree.
        for (EntryRecord entry : records) {
            if (!entry.symlink) continue;
            File target = safeTarget(staging, entry.path);
            if (target.exists() && !target.delete()) throw new IOException("Cannot prepare a symbolic link in restored data.");
            fileMode.createLink(entry.linkTarget, target);
        }
        List<EntryRecord> ordered = new ArrayList<>(records);
        ordered.sort((a, b) -> Integer.compare(depth(b.path), depth(a.path)));
        for (EntryRecord entry : ordered) {
            if (entry.symlink) continue;
            File target = safeTarget(staging, entry.path);
            fileMode.writeMode(target, entry.mode);
            if (entry.modified > 0) target.setLastModified(entry.modified);
        }
    }

    static void recoverInterruptedRestore(File versionDirectory) throws IOException {
        File version = versionDirectory.getCanonicalFile();
        File journal = new File(version, JOURNAL_NAME);
        File staging = new File(version, STAGING_NAME);
        File rootfs = new File(version, "rootfs");
        File currentData = new File(rootfs, "data");
        File previousData = new File(rootfs, PREVIOUS_NAME);
        if (!journal.exists()) {
            deleteTree(staging);
            return;
        }
        if (currentData.exists()) {
            deleteTree(previousData);
        } else if (previousData.exists()) {
            if (!previousData.renameTo(currentData)) {
                throw new IOException("GuestDroid could not recover the original guest data after an interrupted restore.");
            }
        } else {
            File stagedData = new File(staging, "data");
            if (stagedData.exists() && !stagedData.renameTo(currentData)) {
                throw new IOException("GuestDroid could not finish recovering an interrupted restore.");
            }
        }
        deleteTree(staging);
        if (!journal.delete() && journal.exists()) throw new IOException("Cannot clear the guest-data recovery marker.");
    }

    private static File safeTarget(File staging, String name) throws IOException {
        File canonicalRoot = staging.getCanonicalFile();
        File target = new File(staging, name).getCanonicalFile();
        if (!target.toPath().startsWith(canonicalRoot.toPath())) throw new IOException("A backup path escapes the restore directory.");
        return target;
    }

    private static void validateArchivePath(String name, boolean directory) throws IOException {
        if (name == null || !name.startsWith("data/") || name.startsWith("/") || name.indexOf('\\') >= 0
                || name.indexOf('\0') >= 0 || (directory != name.endsWith("/"))) {
            throw new IOException("The backup contains an unsafe path.");
        }
        if ("data/".equals(name)) {
            if (!directory) throw new IOException("The backup contains an invalid root path.");
            return;
        }
        String path = name.substring("data/".length(), directory ? name.length() - 1 : name.length());
        String[] parts = path.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) throw new IOException("The backup contains an unsafe path.");
        }
    }

    private static byte[] readLimited(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) != -1) {
            if (out.size() + n > maxBytes) throw new IOException("The backup manifest is too large.");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static int depth(String path) {
        int count = 0;
        for (int i = 0; i < path.length(); i++) if (path.charAt(i) == '/') count++;
        return count;
    }

    private static int parseInt(String value, String label) throws IOException {
        try {
            return Integer.parseInt(value);
        } catch (RuntimeException e) {
            throw new IOException("Invalid " + label + " in backup manifest.", e);
        }
    }

    private static long parseLong(String value, String label) throws IOException {
        try {
            return Long.parseLong(value);
        } catch (RuntimeException e) {
            throw new IOException("Invalid " + label + " in backup manifest.", e);
        }
    }

    private static void requireIdentity(String versionId, String apiLevel, String imageSha1) throws IOException {
        if (versionId == null || versionId.isEmpty() || apiLevel == null || apiLevel.isEmpty()
                || imageSha1 == null || !imageSha1.matches("(?i)[0-9a-f]{40}")) {
            throw new IOException("The exact installed Android image could not be identified.");
        }
    }

    private static void checkCancelled(Progress progress) throws IOException {
        if (progress != null && progress.isCancelled()) throw new IOException("Operation cancelled.");
    }

    private static void deleteTree(File file) throws IOException {
        if (!file.exists() && !java.nio.file.Files.isSymbolicLink(file.toPath())) return;
        if (java.nio.file.Files.isSymbolicLink(file.toPath())) {
            if (!file.delete()) throw new IOException("Cannot remove temporary symbolic link.");
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            file.setWritable(true, true);
            file.setExecutable(true, true);
            for (File child : children) deleteTree(child);
        } else {
            file.setWritable(true, true);
        }
        if (!file.delete() && file.exists()) throw new IOException("Cannot remove temporary restore data.");
    }

    private static MessageDigest sha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 is unavailable.", e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format("%02x", b & 0xff));
        return out.toString();
    }
}
