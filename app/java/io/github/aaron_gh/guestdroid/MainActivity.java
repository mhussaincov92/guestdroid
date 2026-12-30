package io.github.aaron_gh.guestdroid;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Guest display with a status line and a start and stop control. */
public class MainActivity extends Activity implements GuestService.Listener, Provisioner.Listener {
    private TextView status;
    private Button toggle;
    private LinearLayout bar, limitBar;
    private GuestView guest;
    // Keeps the debug-only emulator SurfaceView alive while no guest process is running.
    private boolean goldfishSmokeTest;
    static final String ACTION_MENU = "io.github.aaron_gh.guestdroid.action.MENU";

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        status = new TextView(this);
        status.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setPadding(24, 0, 24, 0);
        toggle = new Button(this);
        toggle.setOnClickListener(v -> toggleGuest());
        bar.addView(toggle);
        Button versions = new Button(this);
        versions.setText(R.string.android_versions_button);
        versions.setOnClickListener(v -> startActivity(new Intent(this, VersionsActivity.class)));
        bar.addView(versions);
        Button displaySettings = new Button(this);
        displaySettings.setText(R.string.display_settings);
        displaySettings.setOnClickListener(v -> startActivity(new Intent(this, DisplaySettingsActivity.class)));
        bar.addView(displaySettings);
        bar.addView(status, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        root.addView(bar);

        limitBar = new LinearLayout(this);
        limitBar.setOrientation(LinearLayout.HORIZONTAL);
        TextView limit = new TextView(this);
        limit.setText(R.string.child_process_limit);
        limit.setPadding(24, 0, 24, 0);
        Button dev = new Button(this);
        dev.setText(R.string.developer_options);
        dev.setOnClickListener(v -> {
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
            } catch (RuntimeException e) {
                startActivity(new Intent(android.provider.Settings.ACTION_DEVICE_INFO_SETTINGS));
            }
        });
        limitBar.addView(limit, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        limitBar.addView(dev);
        root.addView(limitBar);

        guest = new GuestView(this);
        guest.setMenuCallback(this::showGuestMenu);
        guest.setVisibility(android.view.View.GONE); // until a guest runs (onStateChanged)
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        root.addView(guest, lp);
        setContentView(root);
        // Edge to edge (target SDK 35): system bars, the display cutout and the host's keyboard
        // are kept clear, so the guest display shrinks above the keyboard.
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            // Full screen (a guest runs): the guest display covers the cutout too; only the keyboard is kept clear.
            int types = fullScreenOn ? android.view.WindowInsets.Type.ime() : android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.displayCutout() | android.view.WindowInsets.Type.ime();
            android.graphics.Insets i = insets.getInsets(types);
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return android.view.WindowInsets.CONSUMED;
        });
        guest.connect(GuestService.controlSocket(this).getPath());
        if (saved == null) handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        // Debuggable builds: "am start -a ...action.INSTALL --es path <repository package path>
        // --ez accept_licence true" installs a version without the screens (testing, as AAE's CLI).
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                && "io.github.aaron_gh.guestdroid.action.INSTALL".equals(intent.getAction())
                && intent.getBooleanExtra("accept_licence", false)) {
            final String path = intent.getStringExtra("path");
            new Thread(() -> {
                try {
                    java.util.List<Catalog.Release> all = Catalog.load(getCacheDir());
                    for (Catalog.Release r : all) {
                        if (!r.path.equals(path)) continue;
                        Catalog.Release renderer = Renderer.needed(r.api) ? Renderer.source(all) : null;
                        if (r.licenceText != null) Guests.acceptLicence(this, r.licenceText);
                        if (renderer != null && renderer.licenceText != null) Guests.acceptLicence(this, renderer.licenceText);
                        runOnUiThread(() -> InstallService.start(this, r, renderer));
                        return;
                    }
                    android.util.Log.w("GuestDroid", "No such version: " + path);
                } catch (java.io.IOException e) {
                    android.util.Log.w("GuestDroid", "Catalogue", e);
                }
            }).start();
        }
        // Debuggable builds: "am start -a ...action.TYPE --es text <text>" commits text in the guest
        // as the host's keyboard would (testing).
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                && "io.github.aaron_gh.guestdroid.action.TYPE".equals(intent.getAction()) && intent.getStringExtra("text") != null) {
            InputBridge.commit(intent.getStringExtra("text"), 1);
        }
        // Debuggable builds: "... action.CLIPBOARD --es text <text>" sets the host's clipboard (testing).
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                && "io.github.aaron_gh.guestdroid.action.CLIPBOARD".equals(intent.getAction()) && intent.getStringExtra("text") != null) {
            getSystemService(android.content.ClipboardManager.class)
                    .setPrimaryClip(android.content.ClipData.newPlainText("test", intent.getStringExtra("text")));
        }
        // Debuggable builds only: initialise the real Goldfish host renderer against the
        // current GuestView Surface, then shut it down. This lets CI exercise Android EGL and
        // ANativeWindow without installing or booting a guest root filesystem.
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                && "io.github.aaron_gh.guestdroid.action.GOLDFISH_SMOKE".equals(intent.getAction())) {
            goldfishSmokeTest = true;
            guest.setVisibility(android.view.View.VISIBLE);
            guest.requestLayout();
            guest.post(() -> runGoldfishEmulatorSmokeTest(40));
        }
        // Debuggable builds: check foreground-service type support without starting or modifying a guest.
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                && GuestService.ACTION_COMPATIBILITY_SMOKE.equals(intent.getAction())) {
            startForegroundService(new Intent(this, GuestService.class)
                    .setAction(GuestService.ACTION_COMPATIBILITY_SMOKE));
        }
        if (ACTION_MENU.equals(intent.getAction())) guest.post(this::showGuestMenu);
        // Debuggable builds: "... action.FOLD --ei state 1|2 [--es bounds l,t,r,b]" stands in for the
        // window extensions' folding feature (testing).
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                && "io.github.aaron_gh.guestdroid.action.FOLD".equals(intent.getAction())) {
            String b = intent.getStringExtra("bounds");
            android.graphics.Rect r = null;
            if (b != null) {
                String[] p = b.split(",");
                r = new android.graphics.Rect(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]), Integer.parseInt(p[3]));
            }
            testFold = r;
            testFoldState = intent.getIntExtra("state", 1);
            guest.setHostFold(r, testFoldState);
        }
        // Debuggable builds: "... action.USBTEST" adds a stand-in USB device to the running guest (testing).
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                && "io.github.aaron_gh.guestdroid.action.USBTEST".equals(intent.getAction()) && GuestService.runningRoot() != null) {
            try {
                UsbBridge.testDevice(this, GuestService.runningRoot());
            } catch (java.io.IOException e) {
                android.util.Log.w("GuestDroid", "USB test: " + e);
            }
        }
        // "am start -a ...action.START [--es version <id>]" starts the guest (testing, shortcuts).
        if (GuestService.ACTION_START.equals(intent.getAction()) && intent.getStringExtra("version") != null
                && Installer.installed(GuestService.guestHome(this), intent.getStringExtra("version"))) {
            Guests.select(this, intent.getStringExtra("version"));
        }
        // Only starts: a repeated request while the guest starts must not stop it.
        if (GuestService.ACTION_START.equals(intent.getAction())
                && GuestService.state() != GuestService.State.RUNNING && GuestService.state() != GuestService.State.STARTING) {
            toggleGuest();
        }
    }

    /** Emulator-only host renderer lifecycle check; does not start or modify a guest. */
    private void runGoldfishEmulatorSmokeTest(int attemptsRemaining) {
        android.view.Surface surface = guest.getHolder().getSurface();
        if (surface == null || !surface.isValid()) {
            if (attemptsRemaining <= 0) {
                android.util.Log.e("GuestDroidGoldfishSmoke", "RESULT=FAIL_SURFACE_NOT_READY"
                        + " attached=" + guest.isAttachedToWindow()
                        + " visibility=" + guest.getVisibility()
                        + " size=" + guest.getWidth() + "x" + guest.getHeight()
                        + " surfaceValid=" + (surface != null && surface.isValid()));
                finishGoldfishEmulatorSmokeTest();
                return;
            }
            guest.postDelayed(() -> runGoldfishEmulatorSmokeTest(attemptsRemaining - 1), 100);
            return;
        }

        boolean started = Native.configureGoldfishRenderer(true, 640, 480);
        android.util.Log.i("GuestDroidGoldfishSmoke", "RESULT=" + (started ? "PASS_ATTACH" : "FAIL_ATTACH"));
        if (!started) {
            finishGoldfishEmulatorSmokeTest();
            return;
        }

        guest.postDelayed(() -> {
            boolean stopped = Native.configureGoldfishRenderer(false, 0, 0);
            android.util.Log.i("GuestDroidGoldfishSmoke", "STOP=" + (stopped ? "PASS" : "FAIL"));
            finishGoldfishEmulatorSmokeTest();
        }, 1500);
    }

    private void finishGoldfishEmulatorSmokeTest() {
        goldfishSmokeTest = false;
        onStateChanged(GuestService.state());
    }

    private int hostRotation = -1;

    /** The guest follows the host's rotation (its accelerometer setting off, user_rotation set). */
    private void syncRotation() {
        int r = getDisplay() != null ? getDisplay().getRotation() : 0;
        android.graphics.Rect max = getWindowManager().getMaximumWindowMetrics().getBounds();
        Guests.rememberScreen(this, max.width(), max.height(), r);
        java.io.File root = GuestService.runningRoot();
        if (r == hostRotation || root == null) return;
        android.util.Log.i("GuestDroid", "Host rotation " + r + ": guest rotation " + GuestService.guestRotation(r));
        hostRotation = r;
        new Thread(() -> {
            try {
                new GuestShell(root).run("settings put system accelerometer_rotation 0; settings put system user_rotation "
                        + GuestService.guestRotation(r));
            } catch (java.io.IOException e) {
                android.util.Log.w("GuestDroid", "Guest rotation: " + e);
            }
        }, "GuestRotation").start();
    }

    private final android.hardware.display.DisplayManager.DisplayListener displayListener =
            new android.hardware.display.DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {
                }

                @Override
                public void onDisplayRemoved(int displayId) {
                }

                @Override
                public void onDisplayChanged(int displayId) {
                    syncRotation();
                    guest.applyFold();
                }
            };

    // ---- the host's folding feature (the device's window extensions, where present) ----

    private Object layoutComponent, layoutListener;
    private static android.graphics.Rect testFold; // action.FOLD (testing): replaces what the extensions report
    private static int testFoldState;

    private void startFoldTracking() {
        try {
            Object ext = Class.forName("androidx.window.extensions.WindowExtensionsProvider")
                    .getMethod("getWindowExtensions").invoke(null);
            Object comp = ext.getClass().getMethod("getWindowLayoutComponent").invoke(ext);
            if (comp == null) return;
            for (java.lang.reflect.Method m : comp.getClass().getMethods()) {
                if (!m.getName().equals("addWindowLayoutInfoListener") || m.getParameterCount() != 2) continue;
                Class<?> cb = m.getParameterTypes()[1];
                if (!m.getParameterTypes()[0].isInstance(this) || !cb.isInterface()) continue;
                Object listener = java.lang.reflect.Proxy.newProxyInstance(cb.getClassLoader(), new Class<?>[] { cb },
                        (proxy, method, args) -> {
                            switch (method.getName()) {
                                case "accept": runOnUiThread(() -> onLayoutInfo(args[0])); return null;
                                case "hashCode": return System.identityHashCode(proxy);
                                case "equals": return proxy == args[0];
                                case "toString": return "GuestDroid fold listener";
                                default: return null;
                            }
                        });
                m.invoke(comp, this, listener);
                layoutComponent = comp;
                layoutListener = listener;
                return;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            android.util.Log.i("GuestDroid", "No window extensions: " + e);
        }
    }

    private void stopFoldTracking() {
        if (layoutComponent == null) return;
        for (java.lang.reflect.Method m : layoutComponent.getClass().getMethods()) {
            if (!m.getName().equals("removeWindowLayoutInfoListener") || m.getParameterCount() != 1
                    || !m.getParameterTypes()[0].isInstance(layoutListener)) continue;
            try {
                m.invoke(layoutComponent, layoutListener);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
            }
        }
        layoutComponent = null;
        layoutListener = null;
    }

    /** WindowLayoutInfo: the first folding feature (bounds in window coordinates, state 1 flat or 2 half-opened). */
    private void onLayoutInfo(Object info) {
        android.graphics.Rect bounds = null;
        int state = 1;
        try {
            for (Object f : (java.util.List<?>) info.getClass().getMethod("getDisplayFeatures").invoke(info)) {
                try {
                    state = (Integer) f.getClass().getMethod("getState").invoke(f);
                } catch (NoSuchMethodException notFolding) {
                    continue;
                }
                bounds = (android.graphics.Rect) f.getClass().getMethod("getBounds").invoke(f);
                break;
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            android.util.Log.w("GuestDroid", "Window layout: " + e);
        }
        if (testFold != null) guest.setHostFold(testFold, testFoldState);
        else guest.setHostFold(bounds, state);
    }


    @Override
    protected void onStart() {
        super.onStart();
        getSystemService(android.hardware.display.DisplayManager.class).registerDisplayListener(displayListener, null);
        startFoldTracking();
        syncRotation();
        GuestService.addListener(this);
        Provisioner.addListener(this);
        limitBar.setVisibility(ChildProcessLimit.on(this) ? android.view.View.VISIBLE : android.view.View.GONE);
        onStateChanged(GuestService.state());
    }

    @Override
    protected void onStop() {
        getSystemService(android.hardware.display.DisplayManager.class).unregisterDisplayListener(displayListener);
        stopFoldTracking();
        GuestService.removeListener(this);
        Provisioner.removeListener(this);
        super.onStop();
    }

    private void toggleGuest() {
        Intent i = new Intent(this, GuestService.class);
        if (GuestService.state() == GuestService.State.RUNNING || GuestService.state() == GuestService.State.STARTING) {
            startService(i.setAction(GuestService.ACTION_STOP));
        } else {
            // Microphone for the guest's audio input (asked once; the guest runs without it).
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    && !getPreferences(MODE_PRIVATE).getBoolean("asked_record_audio", false)) {
                getPreferences(MODE_PRIVATE).edit().putBoolean("asked_record_audio", true).apply();
                requestPermissions(new String[] { android.Manifest.permission.RECORD_AUDIO }, 1);
            }
            startForegroundService(i.setAction(GuestService.ACTION_START));
        }
    }

    @Override
    public void onStateChanged(GuestService.State state) {
        int text;
        switch (state) {
            case STARTING: text = R.string.state_starting; break;
            case RUNNING: text = R.string.state_running; break;
            case NOT_INSTALLED: text = R.string.state_not_installed; break;
            case FAILED: text = R.string.state_failed; break;
            case KILLED: text = R.string.state_killed_limit; break;
            default: text = R.string.state_stopped; break;
        }
        String p = Provisioner.status();
        status.setText(state == GuestService.State.RUNNING && !p.isEmpty() ? p : getString(text));
        boolean on = state == GuestService.State.RUNNING || state == GuestService.State.STARTING;
        toggle.setText(on ? R.string.stop_guest : R.string.start_guest);
        // Shown only while a guest runs: SandFly's direct touch area is this view while it is shown.
        boolean running = state == GuestService.State.RUNNING;
        guest.setVisibility(running || goldfishSmokeTest ? android.view.View.VISIBLE : android.view.View.GONE);
        fullScreen(running);
        if (running) guest.requestFocus();
        else if (menu != null) menu.dismiss();
    }

    @Override
    public void onProvisionStatus(String text) {
        if (GuestService.state() == GuestService.State.RUNNING && !text.isEmpty()) status.setText(text);
    }

    // ---- full screen and the guest menu ----

    /** While a guest runs, its display alone fills the screen; the guest menu (volume down held) has the controls. */
    private boolean fullScreenOn;

    private void fullScreen(boolean on) {
        fullScreenOn = on;
        android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.layoutInDisplayCutoutMode = on ? android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
        getWindow().setAttributes(lp);
        getWindow().getDecorView().requestApplyInsets();
        int v = on ? android.view.View.GONE : android.view.View.VISIBLE;
        bar.setVisibility(v);
        limitBar.setVisibility(on || !ChildProcessLimit.on(this) ? android.view.View.GONE : android.view.View.VISIBLE);
        if (getActionBar() != null) {
            if (on) getActionBar().hide();
            else getActionBar().show();
        }
        android.view.WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        if (on) {
            c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            c.hide(android.view.WindowInsets.Type.systemBars());
        } else {
            c.show(android.view.WindowInsets.Type.systemBars());
        }
    }

    private android.app.AlertDialog menu;

    /** Actions the guest has no control for here: its keys and panels, and the guest itself. */
    void showGuestMenu() {
        if (GuestService.state() != GuestService.State.RUNNING || (menu != null && menu.isShowing())) return;
        final int[] labels = { R.string.menu_back, R.string.menu_home, R.string.menu_recents,
                R.string.menu_notifications, R.string.menu_quick_settings, R.string.menu_power,
                R.string.android_versions_button, R.string.display_settings, R.string.menu_restart, R.string.stop_guest };
        String[] items = new String[labels.length];
        for (int i = 0; i < labels.length; i++) items[i] = getString(labels[i]);
        menu = new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.menu_title)
                .setItems(items, (d, which) -> menuAction(labels[which]))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void menuAction(int label) {
        if (label == R.string.menu_back) guest.pressKey(158, 0);              // KEY_BACK
        else if (label == R.string.menu_home) guest.pressKey(172, 0);         // KEY_HOMEPAGE
        else if (label == R.string.menu_power) guest.pressKey(116, 1000);     // KEY_POWER, held: the power menu
        else if (label == R.string.menu_recents) guestShell("input keyevent 187"); // KEYCODE_APP_SWITCH
        else if (label == R.string.menu_notifications)
            guestShell("cmd statusbar expand-notifications 2>/dev/null || service call statusbar 1");
        else if (label == R.string.menu_quick_settings)
            guestShell("cmd statusbar expand-settings 2>/dev/null || service call statusbar 12 i32 -1"); // 7.x: expandSettingsPanel(null)
        else if (label == R.string.android_versions_button) startActivity(new Intent(this, VersionsActivity.class));
        else if (label == R.string.display_settings) startActivity(new Intent(this, DisplaySettingsActivity.class));
        else if (label == R.string.menu_restart) {
            startService(new Intent(this, GuestService.class).setAction(GuestService.ACTION_STOP));
            guest.postDelayed(() -> {
                if (GuestService.state() != GuestService.State.RUNNING && GuestService.state() != GuestService.State.STARTING) {
                    startForegroundService(new Intent(this, GuestService.class).setAction(GuestService.ACTION_START));
                }
            }, 3000);
        } else if (label == R.string.stop_guest) {
            startService(new Intent(this, GuestService.class).setAction(GuestService.ACTION_STOP));
        }
    }

    private void guestShell(String command) {
        java.io.File root = GuestService.runningRoot();
        if (root == null) return;
        new Thread(() -> {
            try {
                new GuestShell(root).run(command);
            } catch (java.io.IOException e) {
                android.util.Log.w("GuestDroid", "Guest menu: " + e);
            }
        }, "GuestMenu").start();
    }

    // Volume keys go to the guest. Volume down held opens the guest menu instead (a timer, not
    // key repeats, which a screen reader or key remapper can hold back).
    private static final int KEY_VOLUMEDOWN = 114, KEY_VOLUMEUP = 115, KEY_MUTE = 113;
    private boolean volumeDownHeld, volumeDownMenu;
    private final Runnable volumeDownLong = () -> {
        if (volumeDownHeld && GuestService.state() == GuestService.State.RUNNING) {
            volumeDownMenu = true;
            showGuestMenu();
        }
    };

    private boolean volumeKey(KeyEvent e) {
        int k = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (e.getAction() != KeyEvent.ACTION_DOWN && e.getAction() != KeyEvent.ACTION_UP) return true;
        if (k == KeyEvent.KEYCODE_VOLUME_DOWN) {
            android.util.Log.i("GuestDroid", "Volume down " + (down ? "down" : "up") + " repeat " + e.getRepeatCount()
                    + " flags 0x" + Integer.toHexString(e.getFlags()) + " device " + e.getDeviceId());
            if (down && e.getRepeatCount() == 0) {
                volumeDownHeld = true;
                volumeDownMenu = false;
                guest.removeCallbacks(volumeDownLong);
                guest.postDelayed(volumeDownLong, android.view.ViewConfiguration.getLongPressTimeout() + 100);
            } else if (!down) {
                guest.removeCallbacks(volumeDownLong);
                if (volumeDownHeld && !volumeDownMenu && !e.isCanceled()) guest.pressKey(KEY_VOLUMEDOWN, 50);
                volumeDownHeld = false;
            }
            return true;
        }
        int code = k == KeyEvent.KEYCODE_VOLUME_UP ? KEY_VOLUMEUP : KEY_MUTE;
        Native.sendInput(GuestView.DEVICE_KEYBOARD, new int[] { 1 /* EV_KEY */, code,
                down ? (e.getRepeatCount() > 0 ? 2 : 1) : 0, 0, 0, 0 });
        return true;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        boolean running = GuestService.state() == GuestService.State.RUNNING;
        if (running && (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN
                || k == KeyEvent.KEYCODE_VOLUME_MUTE)) {
            return volumeKey(e);
        }
        // While the guest display has focus, other keys go to the guest; Power stays with the host.
        if (k != KeyEvent.KEYCODE_POWER && guest.hasFocus() && running && guest.sendKey(e)) {
            return true;
        }
        return super.dispatchKeyEvent(e);
    }
}
