package io.github.aaron_gh.guestdroid;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;

/** Android versions: Google's arm64 system images, installed or available. */
public class VersionsActivity extends Activity implements InstallService.Listener {
    private LinearLayout list;
    private TextView status;
    private ProgressBar bar;
    private Button cancel;
    private Button cancelData;
    private volatile boolean cancelDataOperation;
    private volatile boolean dataOperationRunning;
    private String pendingVersionId;
    private String pendingVersionDescription;
    private static final int REQUEST_CREATE_BACKUP = 2001;
    private static final int REQUEST_OPEN_BACKUP = 2002;

    private static final GuestDataBackup.FileMode GUEST_FILE_MODE = new GuestDataBackup.FileMode() {
        @Override
        public int readMode(File file) throws IOException {
            try {
                return android.system.Os.lstat(file.getAbsolutePath()).st_mode & 0777;
            } catch (android.system.ErrnoException e) {
                throw new IOException("Cannot read guest file permissions.", e);
            }
        }

        @Override
        public String readLink(File file) throws IOException {
            try {
                return android.system.Os.readlink(file.getAbsolutePath());
            } catch (android.system.ErrnoException e) {
                throw new IOException("Cannot read a guest symbolic link.", e);
            }
        }

        @Override
        public void createLink(String target, File file) throws IOException {
            try {
                android.system.Os.symlink(target, file.getAbsolutePath());
            } catch (android.system.ErrnoException e) {
                throw new IOException("Cannot restore a guest symbolic link.", e);
            }
        }

        @Override
        public void writeMode(File file, int mode) throws IOException {
            try {
                android.system.Os.chmod(file.getAbsolutePath(), mode & 0777);
            } catch (android.system.ErrnoException e) {
                throw new IOException("Cannot restore guest file permissions.", e);
            }
        }
    };

    private List<Catalog.Release> releases = new ArrayList<>();

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setTitle(R.string.versions);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        status = new TextView(this);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(status);
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setVisibility(View.GONE);
        root.addView(bar);
        cancel = new Button(this);
        cancel.setText(R.string.cancel_install);
        cancel.setVisibility(View.GONE);
        cancel.setOnClickListener(v -> startService(new android.content.Intent(this, InstallService.class)
                .setAction(InstallService.ACTION_CANCEL)));
        root.addView(cancel);

        cancelData = new Button(this);
        cancelData.setText(R.string.cancel_data_operation);
        cancelData.setVisibility(View.GONE);
        cancelData.setOnClickListener(v -> {
            cancelDataOperation = true;
            status.setText(R.string.data_operation_cancelling);
        });
        root.addView(cancelData);

        TextView free = new TextView(this);
        free.setText(getString(R.string.free_storage,
                Formatter.formatShortFileSize(this, getFilesDir().getUsableSpace())));
        root.addView(free);

        ScrollView scroll = new ScrollView(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);

        if (!InstallService.running()) {
            File home = GuestService.guestHome(this);
            new Thread(() -> Installer.removeLeftovers(home), "Leftovers").start();
        }
        status.setText(R.string.versions_loading);
        new Thread(() -> {
            List<Catalog.Release> r;
            String error = null;
            try {
                r = Catalog.load(getCacheDir());
            } catch (IOException e) {
                r = new ArrayList<>();
                error = e.getMessage();
            }
            final List<Catalog.Release> loaded = r;
            final String err = error;
            runOnUiThread(() -> {
                releases = loaded;
                if (err != null) status.setText(getString(R.string.versions_offline, err));
                else if (!InstallService.running()) status.setText("");
                refresh();
            });
        }, "Catalog").start();
    }

    @Override
    protected void onStart() {
        super.onStart();
        InstallService.addListener(this);
    }

    @Override
    protected void onStop() {
        InstallService.removeListener(this);
        super.onStop();
    }

    @Override
    public void onInstallProgress(String text, int permille, boolean running) {
        // The status line (a live region) changes only with the step: percentages and sizes stay
        // on the progress bar, so screen readers announce each step once.
        String step = text.replaceAll(", \\d+ percent[^\n]*", "");
        if (!step.isEmpty() && !step.contentEquals(status.getText())) {
            status.setText(step);
            bar.setContentDescription(step);
        }
        bar.setVisibility(running ? View.VISIBLE : View.GONE);
        bar.setProgress(permille);
        cancel.setVisibility(running ? View.VISIBLE : View.GONE);
        if (!running) refresh();
    }

    private void refresh() {
        list.removeAllViews();
        File home = GuestService.guestHome(this);
        String selected = Guests.selected(this);
        List<String> shown = new ArrayList<>();
        // Installed versions first, then the rest of Google's list.
        String[] dirs = Installer.versionsDir(home).list();
        if (dirs != null) {
            for (String id : dirs) {
                if (!Installer.installed(home, id)) continue;
                Properties p = Installer.info(home, id);
                String label = p.getProperty("description", id) + ", " + getString(R.string.installed)
                        + (id.equals(selected) ? ", " + getString(R.string.in_use) : "");
                addRow(label, v -> installedActions(id, p.getProperty("description", id)));
                shown.add(id);
            }
        }
        // One row per version; its images (AOSP, Google APIs, Google Play) are chosen on install.
        java.util.LinkedHashMap<String, List<Catalog.Release>> byLevel = new java.util.LinkedHashMap<>();
        for (Catalog.Release r : releases) {
            if (shown.contains(r.id())) continue;
            byLevel.computeIfAbsent(r.apiLevel, k -> new ArrayList<>()).add(r);
        }
        for (List<Catalog.Release> images : byLevel.values()) {
            Catalog.Release first = images.get(0);
            String name = Versions.name(first.apiLevel) + " (API " + first.apiLevel + ")";
            String label = images.size() == 1
                    ? first.describe() + ", " + Formatter.formatShortFileSize(this, first.size)
                    : getString(R.string.version_images, name, images.size());
            addRow(label, v -> {
                if (images.size() == 1) confirmInstall(first);
                else chooseImage(name, images);
            });
        }
    }

    private void chooseImage(String name, List<Catalog.Release> images) {
        String[] items = new String[images.size()];
        for (int i = 0; i < items.length; i++) {
            Catalog.Release r = images.get(i);
            int what = "google_apis".equals(r.tag) ? R.string.image_google_apis
                    : "google_apis_playstore".equals(r.tag) ? R.string.image_playstore : R.string.image_aosp;
            items[i] = getString(what) + ", " + Formatter.formatShortFileSize(this, r.size);
        }
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.image_title, name))
                .setItems(items, (d, which) -> confirmInstall(images.get(which)))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void addRow(String label, View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(click);
        list.addView(b, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void installedActions(String id, String description) {
        String[] items = {
                getString(R.string.use_version),
                getString(R.string.backup_guest_data),
                getString(R.string.restore_guest_data),
                getString(R.string.delete_version)
        };
        new AlertDialog.Builder(this)
                .setTitle(description)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        Guests.select(this, id);
                        status.setText(getString(R.string.version_chosen, description));
                        refresh();
                    } else if (which == 1) {
                        requestBackup(id, description);
                    } else if (which == 2) {
                        requestRestore(id, description);
                    } else {
                        confirmDelete(id, description);
                    }
                })
                .show();
    }

    private boolean guestStoppedForDataOperation() {
        if (dataOperationRunning) {
            status.setText(R.string.data_operation_already_running);
            return false;
        }
        GuestService.State state = GuestService.state();
        if (state == GuestService.State.RUNNING || state == GuestService.State.STARTING) {
            status.setText(R.string.stop_guest_before_data_operation);
            return false;
        }
        return true;
    }

    private void requestBackup(String id, String description) {
        if (!guestStoppedForDataOperation()) return;
        pendingVersionId = id;
        pendingVersionDescription = description;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        intent.putExtra(Intent.EXTRA_TITLE, "GuestDroid-" + id + "-data.gdbackup.zip");
        try {
            startActivityForResult(intent, REQUEST_CREATE_BACKUP);
        } catch (android.content.ActivityNotFoundException e) {
            status.setText(R.string.no_document_picker);
        }
    }

    private void requestRestore(String id, String description) {
        if (!guestStoppedForDataOperation()) return;
        pendingVersionId = id;
        pendingVersionDescription = description;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        try {
            startActivityForResult(intent, REQUEST_OPEN_BACKUP);
        } catch (android.content.ActivityNotFoundException e) {
            status.setText(R.string.no_document_picker);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        String id = pendingVersionId;
        String description = pendingVersionDescription;
        if (id == null || description == null) return;
        if (requestCode == REQUEST_CREATE_BACKUP) {
            createBackup(uri, id, description);
        } else if (requestCode == REQUEST_OPEN_BACKUP) {
            new AlertDialog.Builder(this)
                    .setTitle(getString(R.string.restore_title, description))
                    .setMessage(R.string.restore_warning)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.restore_guest_data, (dialog, which) -> restoreBackup(uri, id, description))
                    .show();
        }
    }

    private GuestDataBackup.Progress dataProgress(String operation) {
        AtomicLong lastAnnounced = new AtomicLong(0);
        return new GuestDataBackup.Progress() {
            @Override
            public boolean isCancelled() {
                return cancelDataOperation;
            }

            @Override
            public void onProgress(String message, long completedBytes, int entries) {
                long previous = lastAnnounced.get();
                if (completedBytes - previous < 16L * 1024 * 1024 && entries % 50 != 0) return;
                if (!lastAnnounced.compareAndSet(previous, completedBytes)) return;
                String announcement = getString(R.string.data_operation_progress, operation,
                        Formatter.formatFileSize(VersionsActivity.this, completedBytes), entries);
                runOnUiThread(() -> status.setText(announcement));
            }
        };
    }

    private void beginDataOperation(String message) {
        dataOperationRunning = true;
        cancelDataOperation = false;
        status.setText(message);
        cancelData.setVisibility(View.VISIBLE);
    }

    private void finishDataOperation(String message) {
        dataOperationRunning = false;
        status.setText(message);
        cancelData.setVisibility(View.GONE);
    }

    private void createBackup(Uri uri, String id, String description) {
        if (!guestStoppedForDataOperation()) return;
        File home = GuestService.guestHome(this);
        File versionDirectory = Installer.versionDir(home, id);
        File root = Installer.rootfs(home, id);
        Properties installedInfo = Installer.info(home, id);
        String apiLevel = installedInfo.getProperty("apiLevel");
        String imageSha1 = installedInfo.getProperty("sha1");
        File dataDirectory = root == null ? null : new File(root, "data");
        if (dataDirectory == null || !dataDirectory.isDirectory() || apiLevel == null
                || imageSha1 == null || !imageSha1.matches("(?i)[0-9a-f]{40}")) {
            status.setText(R.string.guest_data_not_found);
            return;
        }
        beginDataOperation(getString(R.string.backup_starting, description));
        new Thread(() -> {
            try {
                try (OutputStream out = getContentResolver().openOutputStream(uri, "w")) {
                    if (out == null) throw new IOException("The selected backup location could not be opened.");
                    GuestDataBackup.Summary summary = GuestDataBackup.createBackup(
                            dataDirectory, id, apiLevel, imageSha1, out, GUEST_FILE_MODE, dataProgress("Backing up"));
                    runOnUiThread(() -> finishDataOperation(getString(R.string.backup_done,
                            description, Formatter.formatFileSize(this, summary.bytes), summary.entries)));
                }
            } catch (IOException | RuntimeException e) {
                try {
                    android.provider.DocumentsContract.deleteDocument(getContentResolver(), uri);
                } catch (Exception ignored) {
                }
                String message = "Operation cancelled.".equals(e.getMessage())
                        ? getString(R.string.data_operation_cancelled)
                        : getString(R.string.data_operation_failed, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                runOnUiThread(() -> finishDataOperation(message));
            } finally {
                runOnUiThread(() -> cancelData.setVisibility(View.GONE));
            }
        }, "GuestDataBackup").start();
    }

    private void restoreBackup(Uri uri, String id, String description) {
        if (!guestStoppedForDataOperation()) return;
        File home = GuestService.guestHome(this);
        File versionDirectory = Installer.versionDir(home, id);
        Properties installedInfo = Installer.info(home, id);
        String apiLevel = installedInfo.getProperty("apiLevel");
        String imageSha1 = installedInfo.getProperty("sha1");
        if (apiLevel == null || imageSha1 == null || !imageSha1.matches("(?i)[0-9a-f]{40}") || !Installer.installed(home, id)) {
            status.setText(R.string.guest_data_not_found);
            return;
        }
        beginDataOperation(getString(R.string.restore_starting, description));
        new Thread(() -> {
            try {
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    if (in == null) throw new IOException("The selected backup file could not be opened.");
                    GuestDataBackup.Summary summary = GuestDataBackup.restoreBackup(
                            in, versionDirectory, id, apiLevel, imageSha1, GUEST_FILE_MODE, dataProgress("Restoring"));
                    runOnUiThread(() -> finishDataOperation(getString(R.string.restore_done,
                            description, Formatter.formatFileSize(this, summary.bytes), summary.entries)));
                }
            } catch (IOException | RuntimeException e) {
                String message = "Operation cancelled.".equals(e.getMessage())
                        ? getString(R.string.data_operation_cancelled)
                        : getString(R.string.data_operation_failed, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                runOnUiThread(() -> finishDataOperation(message));
            } finally {
                runOnUiThread(() -> cancelData.setVisibility(View.GONE));
            }
        }, "GuestDataRestore").start();
    }

    private void confirmDelete(String id, String description) {
        if (id.equals(Guests.selected(this)) && (GuestService.state() == GuestService.State.RUNNING || GuestService.state() == GuestService.State.STARTING)) {
            status.setText(R.string.stop_before_delete);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.delete_title, description))
                .setMessage(R.string.delete_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.delete_version, (d, w) -> {
                    status.setText(getString(R.string.deleting, description));
                    new Thread(() -> {
                        Files.delete(Installer.versionDir(GuestService.guestHome(this), id));
                        if (id.equals(Guests.selected(this))) Guests.select(this, null);
                        runOnUiThread(() -> {
                            status.setText(getString(R.string.deleted, description));
                            refresh();
                        });
                    }).start();
                })
                .show();
    }

    private void confirmInstall(Catalog.Release r) {
        if (InstallService.running()) {
            status.setText(R.string.install_busy);
            return;
        }
        Catalog.Release renderer = Renderer.needed(r.api) ? Renderer.source(releases) : null;
        askLicence(r, r, renderer);
    }

    /** Shows the licence of {@code l} (the version, then its renderer's) unless accepted, then installs. */
    private void askLicence(Catalog.Release l, Catalog.Release r, Catalog.Release renderer) {
        if (l == null) {
            InstallService.start(this, r, renderer);
            return;
        }
        final Catalog.Release next = l == r ? renderer : null;
        if (l.licenceText != null && !Guests.licenceAccepted(this, l.licenceText)) {
            TextView t = new TextView(this);
            t.setText(l.licenceText);
            t.setTextIsSelectable(true);
            int pad = (int) (16 * getResources().getDisplayMetrics().density);
            t.setPadding(pad, pad, pad, pad);
            ScrollView sv = new ScrollView(this);
            sv.addView(t);
            new AlertDialog.Builder(this)
                    .setTitle(getString(R.string.licence_title, l.describe()))
                    .setView(sv)
                    .setNegativeButton(R.string.decline, (d, w) -> status.setText(R.string.licence_declined))
                    .setOnCancelListener(d -> status.setText(R.string.licence_declined))
                    .setPositiveButton(R.string.accept, (d, w) -> {
                        Guests.acceptLicence(this, l.licenceText);
                        askLicence(next, r, renderer);
                    })
                    .show();
            return;
        }
        askLicence(next, r, renderer);
    }
}
