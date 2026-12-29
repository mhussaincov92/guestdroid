package io.github.aaron_gh.guestdroid;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * After the guest has booted: first-boot setup settings once, nonessential animations disabled
 * on every boot, and the screen reader installed and turned on. Runs through the guest shell.
 */
final class Provisioner {
    private static final String TAG = "GuestDroid";
    private static final String TALKBACK = "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService";
    /** TalkBack 5.0.7 built from source (AOSP flavour), shipped for guests older than Backtalk supports. */
    private static final String TALKBACK5 = "com.android.talkback/com.google.android.marvin.talkback.TalkBackService";

    interface Listener {
        void onProvisionStatus(String text);
    }

    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static volatile Thread thread;
    private static volatile String status = "";

    private Provisioner() {
    }

    static void addListener(Listener l) {
        listeners.add(l);
    }

    static void removeListener(Listener l) {
        listeners.remove(l);
    }

    static String status() {
        return status;
    }

    private static void report(String text) {
        status = text;
        main.post(() -> {
            for (Listener l : listeners) l.onProvisionStatus(text);
        });
    }

    static void cancel() {
        Thread t = thread;
        if (t != null) t.interrupt();
        thread = null;
        report("");
    }

    static void startAfterBoot(Context context, File rootfs) {
        cancel();
        final Context app = context.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                run(app, rootfs);
            } catch (InterruptedException e) {
                // stopped
            } catch (IOException e) {
                Log.w(TAG, "Provisioning failed", e);
                report("Screen reader setup failed: " + e.getMessage());
            }
        }, "GuestProvisioner");
        thread = t;
        t.start();
    }

    private static void run(Context c, File rootfs) throws IOException, InterruptedException {
        GuestShell sh = new GuestShell(rootfs);
        report("Starting Android");
        // Wait for the guest shell, then for the end of boot.
        for (int i = 0; ; i++) {
            if (Thread.interrupted()) throw new InterruptedException();
            if (sh.available()) {
                try {
                    if ("1".equals(sh.run("getprop sys.boot_completed"))) break;
                } catch (IOException ignored) {
                    // not accepting yet
                }
            }
            if (i > 600) throw new IOException("Android did not finish starting.");
            Thread.sleep(1000);
        }
        int api = Integer.parseInt(sh.run("getprop ro.build.version.sdk").trim());
        File marker = new File(rootfs, ".gd/provisioned");
        if (!marker.exists()) {
            report("Applying first start settings");
            sh.run("settings put global device_provisioned 1; settings put secure user_setup_complete 1;"
                    + " settings put global stay_on_while_plugged_in 7; settings put system screen_off_timeout 2147483647;"
                    + " settings put secure show_ime_with_hard_keyboard 0;"
                    + " locksettings set-disabled true; input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard");
            marker.createNewFile();
        }
        /*
         * Keep nonessential Android window effects disabled on every boot, not just the first
         * provision. This is useful for a slower software-rendered guest and reduces unnecessary
         * motion for screen-reader users. It does not disable TalkBack, speech, focus or touch.
         */
        sh.run("settings put global window_animation_scale 0;"
                + " settings put global transition_animation_scale 0;"
                + " settings put global animator_duration_scale 0");
        GuestService.guestBooted();
        // The guest's rotation follows the host's (MainActivity keeps it so).
        android.view.Display d = c.getSystemService(android.hardware.display.DisplayManager.class).getDisplay(android.view.Display.DEFAULT_DISPLAY);
        sh.run("settings put system accelerometer_rotation 0; settings put system user_rotation " + GuestService.guestRotation(d != null ? d.getRotation() : 0));
        // GuestDroid's input method: the host's keyboard and clipboard reach the guest through it.
        if (sh.run("pm path io.github.aaron_gh.guestdroid.input").startsWith("package:")) {
            String ime = "io.github.aaron_gh.guestdroid.input/.InputService";
            // Set again while the guest settles (Android 17 resets it once after boot).
            for (int i = 0; i < 10; i++) {
                if (!sh.run("settings get secure default_input_method").trim().equals(ime)) {
                    Log.i(TAG, "Input method: " + sh.run("ime enable " + ime + "; ime set " + ime).trim());
                }
                Thread.sleep(2000);
            }
        }
        String service = screenReader(c, sh, rootfs, api);
        if (service == null) {
            report(Versions.name(Integer.toString(api)) + " has no screen reader GuestDroid can install yet.");
            return;
        }
        // Android drops services it has not scanned yet right after an install: set them again for a while.
        for (int i = 0; i < 30; i++) {
            String current = sh.run("settings get secure enabled_accessibility_services");
            if (!current.contains(service)) {
                String list = current.isEmpty() || current.equals("null") ? service : current + ":" + service;
                sh.run("settings put secure enabled_accessibility_services " + list + "; settings put secure accessibility_enabled 1");
            }
            if (sh.run("dumpsys accessibility").contains(service.substring(0, service.indexOf('/')))) break;
            Thread.sleep(500);
        }
        report("Screen reader on");
    }

    /** Installs a screen reader if needed and returns its service component, or null. */
    private static String screenReader(Context c, GuestShell sh, File rootfs, int api) throws IOException, InterruptedException {
        if (sh.run("pm path com.google.android.marvin.talkback").startsWith("package:")) return TALKBACK;
        if (api < ScreenReaders.BACKTALK_MIN_API) {
            File apk = new File(rootfs, ".gd/lib/TalkBack5.apk");
            if (!apk.isFile()) return null;
            if (!sh.run("pm path com.android.talkback").startsWith("package:")) {
                report("Installing TalkBack 5.0.7");
                install(sh, rootfs, apk, "TalkBack");
            }
            return TALKBACK5;
        }
        report("Downloading Backtalk");
        File apk = ScreenReaders.backtalk(c);
        String service = ScreenReaders.accessibilityService(c, apk);
        if (service == null) throw new IOException("Backtalk's APK has no accessibility service.");
        String pkg = service.substring(0, service.indexOf('/'));
        if (!sh.run("pm path " + pkg).startsWith("package:")) {
            report("Installing Backtalk");
            install(sh, rootfs, apk, "Backtalk");
        }
        return service;
    }

    private static void install(GuestShell sh, File rootfs, File apk, String name) throws IOException, InterruptedException {
        File tmp = new File(rootfs, "data/local/tmp/gd-screenreader.apk");
        tmp.getParentFile().mkdirs();
        java.nio.file.Files.copy(apk.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
        tmp.setReadable(true, false);
        String out = sh.run("pm install -r /data/local/tmp/gd-screenreader.apk");
        tmp.delete();
        if (!out.contains("Success")) throw new IOException(name + " did not install: " + out);
    }
}
