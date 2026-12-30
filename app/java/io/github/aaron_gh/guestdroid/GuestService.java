package io.github.aaron_gh.guestdroid;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CopyOnWriteArrayList;

/** Runs the guest system (gdsup, proot, guest init) as a foreground service. */
public class GuestService extends Service {
    static final String ACTION_START = "io.github.aaron_gh.guestdroid.action.START";
    static final String ACTION_STOP = "io.github.aaron_gh.guestdroid.action.STOP";
    static final String ACTION_COMPATIBILITY_SMOKE = "io.github.aaron_gh.guestdroid.action.FOREGROUND_SERVICE_SMOKE";
    private static final String TAG = "GuestDroid";
    private static final String CHANNEL = "guest";

    enum State { STOPPED, STARTING, RUNNING, NOT_INSTALLED, FAILED, KILLED }

    interface Listener {
        void onStateChanged(State state);
    }

    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private static volatile State state = State.STOPPED;
    private static final Handler main = new Handler(Looper.getMainLooper());

    private Process process;
    private Thread waiter, starter;
    private HostState hostState; // main thread
    private static volatile File runningRoot;
    private static volatile UsbBridge usbBridge; // main thread
    private static final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());

    /** The guest has booted (Provisioner): host USB devices are offered to it. */
    static void guestBooted() {
        mainHandler.post(() -> {
            UsbBridge u = usbBridge;
            if (u != null) u.start();
        });
    }
    /** The host display's rotation when the guest display was sized (its natural orientation). */
    private static volatile int startRotation;

    /** The guest panel's size (the guest display's natural orientation). */
    static volatile int panelWidth, panelHeight;

    /** The guest rotation that matches host rotation R. */
    static int guestRotation(int r) {
        return (r - startRotation + 4) % 4;
    }

    /** The root filesystem of the running guest, or null. */
    static File runningRoot() {
        return state() == State.RUNNING ? runningRoot : null;
    }
    private boolean stopping;

    static State state() {
        return state;
    }

    static void addListener(Listener l) {
        listeners.add(l);
    }

    static void removeListener(Listener l) {
        listeners.remove(l);
    }

    private static void setState(State s) {
        state = s;
        main.post(() -> {
            for (Listener l : listeners) l.onStateChanged(s);
        });
    }

    static File guestHome(Context c) {
        return new File(c.getFilesDir(), "gd");
    }

    static File controlSocket(Context c) {
        return new File(guestHome(c), "control");
    }

    /** Bound in the guest as /dev/gdaudio (gd-run.sh) for audio.primary.gd. */
    static File audioSocket(Context c) {
        return new File(guestHome(c), "audio");
    }

    /** The root filesystem of the chosen Android version, or null when none is installed. */
    static File rootfs(Context c) {
        File home = guestHome(c);
        String id = Guests.selected(c);
        if (id != null && Installer.installed(home, id)) return Installer.rootfs(home, id);
        File dev = new File(home, "rootfs"); // a root filesystem copied in during development
        return new File(dev, "init").exists() || new File(dev, "system/bin/init").exists() ? dev : null;
    }

    static boolean installed(Context c) {
        return rootfs(c) != null;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            stopGuest();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_COMPATIBILITY_SMOKE.equals(action)) {
            if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
                return START_NOT_STICKY;
            }
            // Exercise the exact foreground-service type used by normal guest startup,
            // but do not start a guest process or touch any installed guest image.
            int type = foregroundServiceType();
            try {
                startForeground(1, notification(), type);
                Log.i(TAG, "FGS_COMPATIBILITY_START=PASS api=" + android.os.Build.VERSION.SDK_INT + " type=" + type);
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf(startId);
                Log.i(TAG, "FGS_COMPATIBILITY_STOP=PASS");
            } catch (RuntimeException e) {
                Log.e(TAG, "FGS_COMPATIBILITY=FAIL api=" + android.os.Build.VERSION.SDK_INT + " type=" + type, e);
                throw e;
            }
            return START_NOT_STICKY;
        }
        // The guest's audio input: recording from the background needs the microphone type.
        startForeground(1, notification(), foregroundServiceType());
        if (process == null && (starter == null || !starter.isAlive())) startGuest();
        return START_NOT_STICKY;
    }

    private int foregroundServiceType() {
        int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        }
        return type;
    }

    @Override
    public void onDestroy() {
        stopGuest();
        super.onDestroy();
    }

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, getString(R.string.channel_guest),
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, GuestService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(getString(R.string.notification_running))
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, getString(R.string.menu_action), PendingIntent.getActivity(this, 2,
                        new Intent(this, MainActivity.class).setAction(MainActivity.ACTION_MENU)
                                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                        PendingIntent.FLAG_IMMUTABLE)).build())
                .addAction(new Notification.Action.Builder(null, getString(R.string.stop_guest), stop).build())
                .setOngoing(true)
                .build();
    }

    private void startGuest() {
        if (!GuestDataBackup.beginGuestSession()) {
            setState(State.FAILED);
            stopSelf();
            return;
        }
        final File root = rootfs(this);
        if (root == null) {
            GuestDataBackup.endGuestSession();
            setState(State.NOT_INSTALLED);
            stopSelf();
            return;
        }
        stopping = false;
        setState(State.STARTING);
        Native.startAudio(audioSocket(this).getPath());
        final String display = displaySpec();
        final int density = displayDensity();
        final String lib = getApplicationInfo().nativeLibraryDir;
        starter = new Thread(() -> {
            Process p = null;
            try {
                killStrays();
                p = launch(root, display, density, lib);
            } catch (IOException | InterruptedException e) {
                Log.e(TAG, "Cannot start the guest system", e);
            }
            final Process started = p;
            main.post(() -> onLaunched(started, root));
        }, "GuestStarter");
        starter.start();
    }

    /** Versions installed before the renderer step: installs it now (worker thread). */
    private void ensureRenderer(File home, File root) throws IOException {
        String level = Installer.info(home, root.getParentFile().getName()).getProperty("apiLevel", "0");
        int api = (int) Double.parseDouble(level);
        if (!Renderer.needed(api) || Renderer.installedIn(root)) return;
        Catalog.Release src = Renderer.source(Catalog.load(getCacheDir()));
        if (src == null) throw new IOException("Google's list of Android versions has no Android 10 image.");
        if (src.licenceText != null && !Guests.licenceAccepted(this, src.licenceText)) {
            throw new IOException("The licence of the Android 10 image, which provides the graphics renderer, is not accepted.");
        }
        Renderer.install(home, root, src, new Installer.Progress() {
            @Override
            public void update(int step, double fraction, String detail) {
            }

            @Override
            public boolean cancelled() {
                return stopping;
            }
        });
    }

    /** Prepares the root filesystem and starts gd-run.sh (worker thread). */
    private Process launch(File root, String display, int density, String lib) throws IOException, InterruptedException {
        if (GuestDataBackup.isOperationInProgress()) {
            throw new IOException("A guest-data backup or restore is in progress. Wait until it finishes before starting the guest.");
        }
        GuestDataBackup.recoverInterruptedRestore(root.getParentFile());
        File home = guestHome(this);
        new File(home, "guest.log").delete(); // a failed start leaves no older guest's log behind
        installGuestFiles(new File(root, ".gd"));
        boolean goldfishRequested = GoldfishRenderer.isEnabled(this);
        boolean goldfishPrepared = goldfishRequested
                && Native.configureGoldfishRenderer(true, panelWidth, panelHeight);
        if (goldfishRequested && !goldfishPrepared) {
            Native.configureGoldfishRenderer(false, 0, 0);
            GoldfishRenderer.setStatus(this,
                    getString(R.string.display_goldfish_unavailable));
        }
        InputBridge.start(this, home); // bound in the guest as /dev/gdinput
        HostState hs = new HostState(this, root);
        main.post(() -> {
            if (hostState != null) hostState.stop();
            hostState = hs;
            hs.start();
        });
        ensureRenderer(home, root);
        copyAsset("gd-run.sh", new File(home, "gd-run.sh"));
        copyAsset("prepare-rootfs.sh", new File(home, "prepare-rootfs.sh"));
        copyAsset("configure-goldfish-rootfs.sh", new File(home, "configure-goldfish-rootfs.sh"));
        copyAsset("vintf-kernel.awk", new File(home, "vintf-kernel.awk"));
        ProcessBuilder prep = new ProcessBuilder("/system/bin/sh", new File(home, "prepare-rootfs.sh").getPath(),
                root.getPath());
        prep.environment().put("TMPDIR", getCacheDir().getPath());
        prep.environment().put("GD_DENSITY", Integer.toString(density));
        if (goldfishPrepared) prep.environment().put("GD_GOLDFISH", "1");
        if (new File(home, "probe").exists()) prep.environment().put("GD_PROBE", "1");
        prep.redirectErrorStream(true);
        prep.redirectOutput(new File(home, "prepare.log"));
        int status = prep.start().waitFor();
        if (status != 0) throw new IOException("prepare-rootfs.sh exited with status " + status);

        if (goldfishPrepared && !new File(root, ".gd/goldfish-active").isFile()) {
            Native.configureGoldfishRenderer(false, 0, 0);
            goldfishPrepared = false;
            GoldfishRenderer.setStatus(this,
                    getString(R.string.display_goldfish_unsupported_guest));
        } else if (goldfishPrepared) {
            GoldfishRenderer.setStatus(this,
                    getString(R.string.display_goldfish_ready));
        }

        ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", new File(home, "gd-run.sh").getPath(),
                "--boot");
        pb.environment().put("GD_LIB", lib);
        pb.environment().put("GD_HOME", home.getPath());
        pb.environment().put("GD_ROOTFS", root.getPath());
        pb.environment().put("GD_DISPLAY", display);
        pb.redirectErrorStream(true);
        pb.redirectOutput(new File(home, "guest.log"));
        return pb.start();
    }

    private void onLaunched(Process started, File root) {
        if (started == null) {
            Native.configureGoldfishRenderer(false, 0, 0);
            GuestDataBackup.endGuestSession();
            stopHostState();
            setState(State.FAILED);
            stopSelf();
            return;
        }
        if (stopping) {
            started.destroy();
            Thread stoppedDuringStart = new Thread(() -> {
                try {
                    started.waitFor();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    Native.configureGoldfishRenderer(false, 0, 0);
                    GuestDataBackup.endGuestSession();
                }
            }, "GuestStoppedDuringStart");
            stoppedDuringStart.start();
            return;
        }
        process = started;
        runningRoot = root;
        usbBridge = new UsbBridge(this, root);
        Provisioner.startAfterBoot(this, root);
        setState(State.RUNNING);
        final Process p = process;
        waiter = new Thread(() -> {
            int status = 0;
            try {
                status = p.waitFor();
                Log.i(TAG, "Guest system exited with status " + status);
            } catch (InterruptedException ignored) {
            }
            // 137: SIGKILL from outside, which the child process limit sends.
            final State end = status == 137 && ChildProcessLimit.on(this) ? State.KILLED : State.STOPPED;
            main.post(() -> {
                GuestDataBackup.endGuestSession();
                if (process == p) {
                    process = null;
                    Native.configureGoldfishRenderer(false, 0, 0);
                    killStrays();
                    stopHostState();
                    setState(end);
                    stopSelf();
                }
            });
        }, "GuestWaiter");
        waiter.start();
    }

    /** The guest display: the host screen's size (even numbers) and density. */
    private String displaySpec() {
        android.view.Display d = getSystemService(android.hardware.display.DisplayManager.class).getDisplay(android.view.Display.DEFAULT_DISPLAY);
        startRotation = d != null ? d.getRotation() : 0;
        android.view.WindowManager wm = getSystemService(android.view.WindowManager.class);
        android.graphics.Rect b = wm.getMaximumWindowMetrics().getBounds();
        int w = b.width(), h = b.height();
        // Foldables (Android 14 and later report every state's size): the guest panel holds each,
        // so the guest's size can follow the host's at 1:1 (GuestView, wm size).
        try {
            // Android 14 and later (not in the public SDK): the bounds of every display state.
            Object all = android.view.WindowManager.class.getMethod("getPossibleMaximumWindowMetrics", int.class)
                    .invoke(wm, android.view.Display.DEFAULT_DISPLAY);
            for (Object o : (java.util.Set<?>) all) {
                android.graphics.Rect r = ((android.view.WindowMetrics) o).getBounds();
                w = Math.max(w, r.width());
                h = Math.max(h, r.height());
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.i(TAG, "Possible window sizes unavailable: " + e);
        }
        // And every screen size seen before (MainActivity), turned to this orientation.
        Guests.rememberScreen(this, b.width(), b.height(), startRotation);
        for (int[] sz : Guests.screens(this)) {
            w = Math.max(w, startRotation % 2 == 1 ? sz[1] : sz[0]);
            h = Math.max(h, startRotation % 2 == 1 ? sz[0] : sz[1]);
        }
        // Lower-resolution profiles reduce the work done by the guest's current software renderer.
        // Keep the host density unchanged so text and controls do not become physically tiny.
        int scale = getSharedPreferences(GuestDisplayProfile.PREFERENCES, MODE_PRIVATE)
                .getInt(GuestDisplayProfile.SCALE_KEY, GuestDisplayProfile.DEFAULT_SCALE_PERCENT);
        w = GuestDisplayProfile.scaleDimension(w, scale);
        h = GuestDisplayProfile.scaleDimension(h, scale);
        panelWidth = w & ~1;
        panelHeight = h & ~1;
        return panelWidth + "x" + panelHeight + "@" + displayDensity();
    }

    private int displayDensity() {
        return getResources().getDisplayMetrics().densityDpi;
    }

    private void stopHostState() {
        if (hostState != null) hostState.stop();
        hostState = null;
        UsbBridge u = usbBridge;
        usbBridge = null;
        if (u != null) u.stop();
    }

    /**
     * Ends guest processes left running: every process of this app's user ID but the app's own.
     * Only the guest and its launch scripts run under it, and a guest whose proot or gdsup ended
     * early (the app process killed, an update) leaves its daemons running untraced, some of them
     * spinning on the CPU. Called with no guest running.
     */
    static void killStrays() {
        int me = android.os.Process.myPid(), uid = android.os.Process.myUid(), n = 0;
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return;
        for (File f : procs) {
            String name = f.getName();
            if (name.isEmpty() || !Character.isDigit(name.charAt(0))) continue;
            int pid;
            try {
                pid = Integer.parseInt(name);
            } catch (NumberFormatException e) {
                continue;
            }
            if (pid == me) continue;
            try {
                if (android.system.Os.stat(f.getPath()).st_uid != uid) continue;
                android.system.Os.kill(pid, android.system.OsConstants.SIGKILL);
                n++;
            } catch (android.system.ErrnoException ignored) {
            }
        }
        if (n > 0) Log.i(TAG, "Ended " + n + " guest processes left running");
    }

    private void stopGuest() {
        stopping = true;
        Native.configureGoldfishRenderer(false, 0, 0);
        stopHostState();
        Provisioner.cancel();
        Process p = process;
        process = null;
        if (p != null) p.destroy(); // SIGTERM: gdsup stops proot and all guest processes
        else if (starter == null || !starter.isAlive()) GuestDataBackup.endGuestSession();
        setState(State.STOPPED);
    }

    /** GuestDroid's guest-side programs and HAL modules (assets/guest/{bin,lib}). */
    private void installGuestFiles(File gd) throws IOException {
        for (String dir : new String[] { "bin", "lib" }) {
            String[] names = getAssets().list("guest/" + dir);
            if (names == null) continue;
            for (String n : names) {
                File to = new File(gd, dir + "/" + n);
                copyAsset("guest/" + dir + "/" + n, to);
                to.setExecutable(true, false);
                to.setReadable(true, false);
            }
        }
    }

    private void copyAsset(String name, File to) throws IOException {
        to.getParentFile().mkdirs();
        try (InputStream in = getAssets().open(name); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }
}
